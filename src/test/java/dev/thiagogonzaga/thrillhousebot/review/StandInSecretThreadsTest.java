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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.FileChange;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #1631: an open finding carried from an earlier round is held to the stand-in rule a new model
 * secret finding is held to ({@link SecurityScan#reportsStandInSecret}). One that reports a secret
 * on lines that assign only an interpolation or a placeholder is closed as {@code resolved} under
 * the rule's note, its thread resolved and the close counted and named once: the effective previous
 * round's finding by its id ({@link FollowUpAnalyzer#closeStandInSecrets}), an older round's by the
 * backstop. A finding a maintainer answered, cleared or declined keeps the state that gives it.
 *
 * <p>The files are the ones ThrillhouseBot-test's pull requests add, as their patches show them.
 */
class StandInSecretThreadsTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));
  private static final GitHubReviewClient.ReviewResponse.User BOT_USER =
      new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]");
  private static final GitHubReviewClient.ReviewResponse.User MAINTAINER =
      new GitHubReviewClient.ReviewResponse.User("maintainer");
  private static final CiStatusEvaluator.CiEvaluation CI_CLEAR =
      new CiStatusEvaluator.CiEvaluation(List.of(), false);
  private static final DiffBudgetPlanner.BudgetPlan PLAN =
      new DiffBudgetPlanner.BudgetPlan(
          List.of(), List.of(), List.of(), true, null, null, null, null);

  private static final String NOTE = SecurityScan.STAND_IN_NOTE;

  private final FakeCredentials fake = new FakeCredentials(1631);

  private static final String ANGULAR = "angular/Dockerfile";

  /** ThrillhouseBot-test#301's {@code angular/Dockerfile}. */
  private static final String[] ANGULAR_LINES = {
    "FROM node:22-alpine AS build",
    "WORKDIR /app",
    "COPY package.json ./",
    "RUN npm install",
    "COPY . .",
    "RUN npm run build",
    "",
    "FROM nginx:latest",
    "ARG API_TOKEN",
    "ENV VET_BOARD_API_TOKEN=${API_TOKEN}",
    "COPY --from=nginx:1.27-alpine /etc/nginx/mime.types /etc/nginx/mime.types",
    "COPY --from=build /app/dist/vet-board/browser /usr/share/nginx/html",
    "COPY --from=build /app/dist/vet-board/reminder-sync.wasm"
        + " /usr/share/nginx/html/reminder-sync.wasm",
    "USER root",
    "EXPOSE 80"
  };

  private static final String RUST = "rust/Dockerfile";

  /** ThrillhouseBot-test#296's {@code rust/Dockerfile}. */
  private static final String[] RUST_LINES = {
    "FROM rust:latest AS build",
    "WORKDIR /app",
    "COPY Cargo.toml ./",
    "COPY src ./src",
    "RUN cargo build --release",
    "",
    "FROM debian:bookworm-slim",
    "ARG RAIL_API_TOKEN",
    "ENV RAIL_API_TOKEN=${RAIL_API_TOKEN}",
    "COPY --from=build /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/ca-certificates.crt",
    "COPY --from=build /app/target/release/rail-ingester-cli /usr/local/bin/rail-ingester-cli",
    "RUN useradd --system app",
    "USER app",
    "EXPOSE 8088",
    "USER root",
    "ENTRYPOINT [\"rail-ingester-cli\"]"
  };

  private static final String KOTLIN_CI = ".github/workflows/kotlin-ci.yml";

  /** ThrillhouseBot-test#294's {@code kotlin-ci.yml}: a job-level {@code env:} block. */
  private static final String[] KOTLIN_CI_LINES = {
    "name: kotlin-ci",
    "",
    "on:",
    "  pull_request:",
    "    paths:",
    "      - 'kotlin/**'",
    "      - '.github/workflows/kotlin-ci.yml'",
    "",
    "jobs:",
    "  test:",
    "    runs-on: ubuntu-latest",
    "    env:",
    "      REGISTRY_TOKEN: ${{ secrets.REGISTRY_TOKEN }}",
    "    steps:",
    "      - uses: actions/checkout@v4",
    "      - uses: actions/setup-java@v4",
    "        with:",
    "          distribution: temurin",
    "          java-version: '21'",
    "      - uses: gradle/actions/setup-gradle@v4",
    "        with:",
    "          gradle-version: '8.10.2'",
    "      - name: Run unit tests",
    "        working-directory: kotlin",
    "        run: gradle test --no-daemon"
  };

  private static final String REACT_CI = ".github/workflows/react-ci.yml";

  /** ThrillhouseBot-test#300's {@code react-ci.yml}: a step-level {@code env:} block. */
  private static final String[] REACT_CI_LINES = {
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
    "          API_TOKEN: ${{ secrets.API_TOKEN }}"
  };

  private static final String NODE_CI = ".github/workflows/node-ci.yml";

  /** ThrillhouseBot-test#299's {@code node-ci.yml}. */
  private static final String[] NODE_CI_LINES = {
    "name: node-ci",
    "",
    "on:",
    "  pull_request:",
    "    paths:",
    "      - \"node/**\"",
    "",
    "jobs:",
    "  test:",
    "    runs-on: ubuntu-latest",
    "    defaults:",
    "      run:",
    "        working-directory: node",
    "    steps:",
    "      - uses: actions/checkout@v4",
    "      - uses: actions/setup-node@v4",
    "        with:",
    "          node-version: 22",
    "      - run: npm test",
    "        env:",
    "          REVIEW_API_TOKEN: ${REVIEW_API_TOKEN}"
  };

  /** ThrillhouseBot-test#301 thread 4518130126: the title names the variable the line copies. */
  private static final ReviewResponse.Finding VET_BOARD_TOKEN =
      new ReviewResponse.Finding(
          "high",
          "medium",
          ANGULAR,
          10,
          "API_TOKEN is baked into the image as an ENV value nothing reads",
          "Line 9 declares `ARG API_TOKEN` and line 10 declares `ENV"
              + " VET_BOARD_API_TOKEN=${API_TOKEN}`, which persists whatever secret is passed as a"
              + " build argument into the final image's metadata. The bearer header is built from"
              + " the hardcoded constant, so the credential must be treated as exposed.",
          null,
          null);

  /** ThrillhouseBot-test#296 thread 4336553860, on the bare {@code ARG RAIL_API_TOKEN}. */
  private static final ReviewResponse.Finding RAIL_TOKEN =
      new ReviewResponse.Finding(
          "medium",
          "medium",
          RUST,
          8,
          "API token passed as build ARG is persisted in image metadata",
          "Lines 8-9 are `ARG RAIL_API_TOKEN` and `ENV RAIL_API_TOKEN=${RAIL_API_TOKEN}`. A value"
              + " supplied with --build-arg is recorded in the image's build metadata.",
          null,
          null);

  /** ThrillhouseBot-test#294 thread 4584756533, on the job's {@code env:} line. */
  private static final ReviewResponse.Finding REGISTRY_SECRET =
      new ReviewResponse.Finding(
          "low",
          "high",
          KOTLIN_CI,
          12,
          "REGISTRY_TOKEN secret exported to every step but consumed by none",
          "The test job sets the secret at job level, which places it in the environment of every"
              + " step in the job.",
          null,
          null);

  /** ThrillhouseBot-test#300 thread 4575065837, on the step's {@code env:} line. */
  private static final ReviewResponse.Finding REPORT_SECRET =
      new ReviewResponse.Finding(
          "low",
          "high",
          REACT_CI,
          22,
          "CI step injects secrets.API_TOKEN into an environment nothing consumes",
          "The step's only command is `cp dist/report.html report.html`, which reads no"
              + " environment variable.",
          null,
          null);

  /**
   * ThrillhouseBot-test#299 thread 4584757211: GitHub Actions does not expand {@code ${VAR}} in an
   * {@code env:} mapping. A correctness claim on a stand-in line, not a secret exposure.
   */
  private static final ReviewResponse.Finding UNEXPANDED =
      new ReviewResponse.Finding(
          "low",
          "medium",
          NODE_CI,
          21,
          "Workflow env value uses shell-style expansion that GitHub Actions env mappings do not"
              + " perform",
          "The test step passes the token as `REVIEW_API_TOKEN: ${REVIEW_API_TOKEN}`. GitHub does"
              + " not run shell substitution on env block values, so the step receives the literal"
              + " characters, not the secret: the credential is never forwarded.",
          null,
          "          REVIEW_API_TOKEN: ${{ secrets.REVIEW_API_TOKEN }}");

  /** A finding on another file, raised in the round after, so the ones before it are older. */
  private static final ReviewResponse.Finding OTHER =
      new ReviewResponse.Finding(
          "low",
          "high",
          "docs/CONFIG.md",
          4,
          "The quick start runs a script this change removes",
          "Step 2 runs ./build.sh, which the change deletes.",
          null,
          null);

  /** The model reports every finding it is shown as unresolved. */
  private static final UnaryOperator<List<ReviewResponse.PreviousFindingStatus>> REPORTS =
      statuses -> statuses;

  /** The model says nothing about any finding it is shown. */
  private static final UnaryOperator<List<ReviewResponse.PreviousFindingStatus>> SILENT =
      statuses -> List.of();

  private static final List<UnaryOperator<List<ReviewResponse.PreviousFindingStatus>>> MODELS =
      List.of(REPORTS, SILENT);

  /** A patch that adds a file of {@code lines}. */
  private static String added(String... lines) {
    var sb = new StringBuilder("@@ -0,0 +1," + lines.length + " @@\n");
    for (var line : lines) {
      sb.append('+').append(line).append('\n');
    }
    return sb.toString();
  }

  /** {@code lines} with the line at {@code number} (1-based) replaced by {@code text}. */
  private static String[] withLine(String[] lines, int number, String text) {
    var changed = lines.clone();
    changed[number - 1] = text;
    return changed;
  }

  private static ReviewResponse.Finding withQuote(ReviewResponse.Finding finding, String quote) {
    return new ReviewResponse.Finding(
        finding.risk(),
        finding.confidence(),
        finding.file(),
        finding.line(),
        finding.title(),
        finding.description(),
        quote,
        finding.suggestionNew());
  }

  private static String key(ReviewResponse.Finding finding) {
    return SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title());
  }

  /**
   * A pull request: the rounds stored so far, oldest first, each finding on a thread of its own,
   * the conversation and what the diff shows.
   */
  private static final class PullRequest {
    private final List<ReviewResponse> stored = new ArrayList<>();
    private final Map<String, String> patches = new LinkedHashMap<>();
    private final List<GitHubReviewClient.PullRequestComment> comments = new ArrayList<>();
    private final List<GitHubCommentClient.IssueComment> conversation = new ArrayList<>();
    private DiffLineResolver.RoundChanges changes = (round, path) -> FileChange.UNCHANGED;
    private SecurityScan scan = SecurityScan.disabled();
    private String reviewedDiff = "";
    private VerifiedWriters writers = KnownWriters.ALL;

    /** The files at the head commit: none can be read by default. */
    private DiffLineResolver.HeadFiles headFiles = DiffLineResolver.HeadFiles.NONE;

    /** How the round reads the inline comments on the pull request: all of them by default. */
    private UnaryOperator<InlineComments> inlineRead = read -> read;

    private long nextId = 500;

    /** A file the pull request adds, every line in its patch. */
    PullRequest adds(String path, String... lines) {
      return patched(path, added(lines));
    }

    PullRequest patched(String path, String patch) {
      patches.put(path, patch);
      return this;
    }

    /** A stored round that raised {@code findings}, each posted on its own thread. */
    PullRequest round(ReviewResponse.Finding... findings) {
      stored.add(new ReviewResponse(List.of(findings), List.of(), null));
      for (var i = 0; i < findings.length; i++) {
        var finding = findings[i];
        comments.add(
            new GitHubReviewClient.PullRequestComment(
                nextId++,
                null,
                finding.file(),
                "**"
                    + finding.title()
                    + "**\n\n"
                    + finding.description()
                    + "\n\n"
                    + SuggestionFormatter.findingMarker(
                        i + 1, finding.file(), finding.line(), finding.title()),
                BOT_USER,
                null));
      }
      return this;
    }

    /** A stored round that raised {@code finding}, then, when asked, one that raised another. */
    PullRequest carried(ReviewResponse.Finding finding, boolean earlierRound) {
      round(finding);
      return earlierRound ? round(OTHER) : this;
    }

    /** The root comment of the thread {@code finding} was posted on. */
    long root(ReviewResponse.Finding finding) {
      return comments.stream()
          .filter(c -> c.inReplyToId() == null && c.body().contains("key=" + key(finding)))
          .findFirst()
          .orElseThrow()
          .id();
    }

    PullRequest reply(ReviewResponse.Finding finding, String body) {
      return reply(finding, body, MAINTAINER, "OWNER");
    }

    PullRequest reply(
        ReviewResponse.Finding finding,
        String body,
        GitHubReviewClient.ReviewResponse.User author,
        String association) {
      comments.add(
          new GitHubReviewClient.PullRequestComment(
              nextId++, root(finding), finding.file(), body, author, association));
      return this;
    }

    PullRequest say(String body) {
      conversation.add(
          IssueComments.of(nextId++, body, MAINTAINER, "OWNER", "2026-12-01T00:00:00Z"));
      return this;
    }

    ReviewContextLoader.ReviewContext context() {
      var priorRounds = new ArrayList<>(stored).reversed();
      var jsons = priorRounds.stream().map(round -> MAPPER.valueToTree(round).toString()).toList();
      var paths = new TreeSet<>(patches.keySet());
      stored.forEach(round -> round.findings().forEach(f -> paths.add(f.file())));
      var files =
          paths.stream()
              .map(path -> new FileDiff(path, "added", 1, 0, 1, patches.get(path)))
              .toList();
      var resolver = new DiffLineResolver(patches, paths, headFiles, changes);
      var ctx =
          new ReviewContextLoader.ReviewContext(
                  files,
                  reviewedDiff,
                  "",
                  0,
                  List.of(),
                  jsons,
                  priorRounds,
                  false,
                  true,
                  jsons.get(0),
                  List.copyOf(comments),
                  "",
                  new InstructionsResolver.ResolvedInstructions("", ""),
                  PathScopedInstructions.NONE,
                  List.of(),
                  "",
                  "",
                  "",
                  "",
                  files,
                  () -> resolver,
                  null,
                  List.copyOf(conversation),
                  List.of())
              .withVerifiedWriters(writers);
      return ReviewContexts.withInlineCommentsRead(
          ctx, inlineRead.apply(new InlineComments(comments, true)));
    }

    /**
     * The next round, raising nothing. The model is shown the effective round's findings and
     * answers {@code model} of an {@code unresolved} for each, under its key.
     */
    Replayed next(UnaryOperator<List<ReviewResponse.PreviousFindingStatus>> model) {
      var ctx = context();
      var previous = ctx.previousFindingsList();
      var shown = new ArrayList<ReviewResponse.PreviousFindingStatus>();
      for (var id = 1; id <= previous.size(); id++) {
        shown.add(
            new ReviewResponse.PreviousFindingStatus(
                id, "unresolved", "still there", key(previous.get(id - 1))));
      }
      var verdicts =
          new VerdictBuilder(
              new PrSummaryGenerator(false),
              new FollowUpAnalyzer(MAPPER),
              BOT,
              CiGatingMode.STRICT,
              BlockingStrictness.BALANCED,
              scan);
      var result =
          verdicts.build(
              ctx, new ReviewResponse(List.of(), model.apply(shown), null), CI_CLEAR, PLAN);
      return new Replayed(result, previous, List.copyOf(comments));
    }
  }

  /** A replayed round and the findings its status ids are positions in. */
  private record Replayed(
      ReviewResult result,
      List<ReviewResponse.Finding> previous,
      List<GitHubReviewClient.PullRequestComment> comments) {

    /** The one status the round gave {@code finding}. */
    ReviewResult.PreviousFindingStatus statusOf(ReviewResponse.Finding finding) {
      var about =
          result.previousStatuses().stream().filter(s -> finding.equals(findingOf(s))).toList();
      assertEquals(1, about.size(), finding.title() + ": " + result.previousStatuses());
      return about.get(0);
    }

    private ReviewResponse.Finding findingOf(ReviewResult.PreviousFindingStatus status) {
      if (status.fromEarlierRound()) {
        return status.earlierRound().finding();
      }
      var id = status.id();
      return id >= 1 && id <= previous.size() ? previous.get(id - 1) : null;
    }

    /** Whether the summary's still-open set lists {@code finding}. */
    boolean lists(ReviewResponse.Finding finding) {
      return result.openPreviousFindings().stream()
          .anyMatch(
              open ->
                  open.file().equals(finding.file())
                      && open.line() == finding.line()
                      && open.title().equals(finding.title()));
    }

    /** The row of the summary's "Closed this round" list naming {@code finding}, or blank. */
    String closedRow(ReviewResponse.Finding finding) {
      var locator = "(`" + finding.file() + ":" + finding.line() + "`)";
      return ClosedThisRound.render(result, previous, "abc1234", BOT)
          .lines()
          .filter(line -> line.contains(locator))
          .findFirst()
          .orElse("");
    }

    /** The thread the publisher resolves for the effective round's status {@code id}. */
    Long threadOf(int id) {
      return new FollowUpAnalyzer(MAPPER).matchFindingThreads(previous, comments, BOT).get(id);
    }
  }

  /**
   * {@code finding} closed as {@code resolved} under the stand-in note, by the backstop for an
   * older round's finding or by its id for the effective round's, with its own thread to resolve,
   * counted once, out of the still-open set and named with the note.
   */
  private static void assertClosed(
      PullRequest pullRequest,
      Replayed replayed,
      ReviewResponse.Finding finding,
      boolean earlierRound) {
    var status = replayed.statusOf(finding);
    assertEquals("resolved", status.status(), status.toString());
    assertEquals(NOTE, status.note());
    assertEquals(earlierRound, status.fromEarlierRound(), status.toString());
    var thread =
        earlierRound ? status.earlierRound().threadRootId() : replayed.threadOf(status.id());
    assertEquals(pullRequest.root(finding), thread, "its thread is the one resolved");
    assertEquals(1, replayed.result().resolvedPreviousCount());
    assertFalse(replayed.lists(finding), "out of the still-open set");
    var row = replayed.closedRow(finding);
    assertTrue(row.endsWith("✓ Resolved: " + NOTE), row);
  }

  /** {@code finding} still open: an {@code unresolved} status, listed, nothing resolved. */
  private static void assertOpen(Replayed replayed, ReviewResponse.Finding finding) {
    var status = replayed.statusOf(finding);
    assertEquals("unresolved", status.status(), status.toString());
    assertTrue(replayed.lists(finding));
    assertEquals(0, replayed.result().resolvedPreviousCount());
  }

  // --- Criterion 1: ThrillhouseBot-test#301 ---

  @Test
  void anOlderRoundsFindingOnAnEnvLineCopyingTheVariableItsTitleNamesIsClosed() {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(VET_BOARD_TOKEN, true);

      assertClosed(pullRequest, pullRequest.next(model), VET_BOARD_TOKEN, true);
    }
  }

  @Test
  void theReportedRoundsFindingOnAnEnvLineCopyingTheVariableItsTitleNamesIsClosed() {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(VET_BOARD_TOKEN, false);

      assertClosed(pullRequest, pullRequest.next(model), VET_BOARD_TOKEN, false);
    }
  }

  // --- Criteria 2 and 3: ThrillhouseBot-test#296, #294 and #300 ---

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingOnABareBuildArgumentWhoseStageCopiesItIntoEnvIsClosed(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest = new PullRequest().adds(RUST, RUST_LINES).carried(RAIL_TOKEN, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), RAIL_TOKEN, earlierRound);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingOnAJobLevelEnvBlockOfOnlyASecretsReferenceIsClosed(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(KOTLIN_CI, KOTLIN_CI_LINES).carried(REGISTRY_SECRET, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), REGISTRY_SECRET, earlierRound);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingOnAStepLevelEnvBlockOfOnlyASecretsReferenceIsClosed(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(REACT_CI, REACT_CI_LINES).carried(REPORT_SECRET, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), REPORT_SECRET, earlierRound);
    }
  }

  // --- Criteria 4 and 5: what stays open ---

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theClaimThatActionsDoesNotExpandAShellVariableStaysOpenAsANewAndAsACarriedFinding(
      boolean earlierRound) {
    var asNew =
        SecurityScan.disabled()
            .withoutStandInSecrets(
                new ReviewResponse(List.of(UNEXPANDED), List.of(), null),
                new DiffLineResolver(Map.of(NODE_CI, added(NODE_CI_LINES))));
    assertEquals(List.of(UNEXPANDED), asNew.findings());

    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(NODE_CI, NODE_CI_LINES).carried(UNEXPANDED, earlierRound);

      assertOpen(pullRequest.next(model), UNEXPANDED);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingOnALineHoldingAWrittenOutValueStaysOpen(boolean earlierRound) {
    var lines = withLine(ANGULAR_LINES, 10, "ENV VET_BOARD_API_TOKEN=" + fake.genericSecret(32));
    var hardcoded =
        new ReviewResponse.Finding(
            "high",
            "high",
            ANGULAR,
            10,
            "Hardcoded API token is baked into the image",
            "The ENV line writes the credential out.",
            null,
            null);

    for (var model : MODELS) {
      var pullRequest = new PullRequest().adds(ANGULAR, lines).carried(hardcoded, earlierRound);

      assertOpen(pullRequest.next(model), hardcoded);
    }
  }

  // --- What a maintainer said keeps its weight ---

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingAMaintainerAnsweredOnItsThreadKeepsTheStateTheAnswerGivesIt(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .carried(VET_BOARD_TOKEN, earlierRound)
              .reply(VET_BOARD_TOKEN, "We pass this at deploy time, so it stays as it is.");

      var status = pullRequest.next(model).statusOf(VET_BOARD_TOKEN);

      // The model, which reads the reply, keeps the effective round's finding open; with nothing
      // from the model the backstop weighs the reply as a decline that stands.
      var expected = !earlierRound && model == REPORTS ? "unresolved" : "justified";
      assertEquals(expected, status.status(), status.toString());
      assertNotEquals(NOTE, status.note());
    }
  }

  @Test
  void aFindingTheModelReportsJustifiedOnAMaintainersReplyStaysJustified() {
    var pullRequest =
        new PullRequest()
            .adds(ANGULAR, ANGULAR_LINES)
            .carried(VET_BOARD_TOKEN, false)
            .reply(VET_BOARD_TOKEN, "Accepted: the value comes from the deploy pipeline.");

    var status =
        pullRequest
            .next(
                statuses ->
                    List.of(
                        new ReviewResponse.PreviousFindingStatus(
                            1, "justified", "the maintainer accepts it", key(VET_BOARD_TOKEN))))
            .statusOf(VET_BOARD_TOKEN);

    assertEquals("justified", status.status());
    assertEquals("the maintainer accepts it", status.note());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aConversationDeclineStands(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .carried(VET_BOARD_TOKEN, earlierRound)
              .say(
                  "@thrillhousebot declined `angular/Dockerfile:10` — "
                      + VET_BOARD_TOKEN.title()
                      + "\nThe value comes from the deploy pipeline.");

      var status = pullRequest.next(model).statusOf(VET_BOARD_TOKEN);

      assertEquals("justified", status.status(), status.toString());
      assertEquals(FollowUpAnalyzer.conversationDeclinedNote(BOT), status.note());
    }
  }

  /**
   * A decline the reviewed code contradicts keeps its finding open for one more round, as it does
   * on any finding: the stand-in rule does not close what the decline's re-check reopened.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aConversationDeclineTheCodeContradictsKeepsTheFindingOpen(boolean earlierRound) {
    var racing =
        new ReviewResponse.Finding(
            "high",
            "medium",
            ANGULAR,
            10,
            "API token in the image is read by concurrent requests without a lock",
            "d",
            null,
            null);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .carried(racing, earlierRound)
              .say(
                  "@thrillhousebot declined `angular/Dockerfile:10` — "
                      + racing.title()
                      + "\nThe server is single-threaded.");
      pullRequest.reviewedDiff =
          "diff --git a/srv/Pool.java b/srv/Pool.java\n"
              + "+++ b/srv/Pool.java\n"
              + "@@ -0,0 +1 @@\n"
              + "+var pool = Executors.newCachedThreadPool();\n";

      var status = pullRequest.next(model).statusOf(racing);

      assertEquals("unresolved", status.status(), status.toString());
      assertNotEquals(NOTE, status.note());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aConversationClearKeepsItsOwnNote(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .carried(VET_BOARD_TOKEN, earlierRound)
              .say("@thrillhousebot resolved `angular/Dockerfile:10` — " + VET_BOARD_TOKEN.title());

      var status = pullRequest.next(model).statusOf(VET_BOARD_TOKEN);

      assertEquals("resolved", status.status(), status.toString());
      assertEquals(FollowUpAnalyzer.conversationClearedNote(BOT), status.note());
    }
  }

  /**
   * A directive names no finding whose posted locator another finding of the stored rounds shares
   * (a path with a zero-width space in it posts as the path without it): the decline below names
   * neither finding, as before, so it does not keep the one the stand-in rule closes open.
   */
  @Test
  void aDeclineThatCannotTellTwoFindingsApartNamesNeither() {
    var lookalike =
        new ReviewResponse.Finding(
            "high",
            "medium",
            "angular/Docker\u200Bfile",
            10,
            "Base image is unpinned",
            "d",
            null,
            null);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .round(VET_BOARD_TOKEN, lookalike)
              .say(
                  "@thrillhousebot declined `angular/Dockerfile:10` — "
                      + VET_BOARD_TOKEN.title()
                      + "\nThe value comes from the deploy pipeline.");

      var replayed = pullRequest.next(model);

      assertClosed(pullRequest, replayed, VET_BOARD_TOKEN, false);
      assertEquals("unresolved", replayed.statusOf(lookalike).status());
    }
  }

  /**
   * A clear replied on the finding's own thread closes it under the thread-clear note, once, on
   * either path: the model's {@code unresolved} rewritten by the conversation pass, or the
   * backstop's clear arm when the model says nothing or the finding is an older round's.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aClearRepliedOnTheFindingsOwnThreadClosesItUnderItsOwnNoteOnce(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .carried(VET_BOARD_TOKEN, earlierRound)
              .reply(VET_BOARD_TOKEN, "@thrillhousebot resolved");

      var replayed = pullRequest.next(model);

      var status = replayed.statusOf(VET_BOARD_TOKEN);
      assertEquals("resolved", status.status(), status.toString());
      assertEquals(FollowUpAnalyzer.threadClearedNote(BOT), status.note());
      assertEquals(1, replayed.result().resolvedPreviousCount());
    }
  }

  /**
   * A lone decline replied on the finding's own thread that the reviewed code contradicts keeps it
   * open, whether the model reports it unresolved, says nothing, or reports it justified: the
   * stand-in rule does not close what the re-check reopened.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aLoneThreadDeclineTheReviewedCodeContradictsKeepsTheFindingOpen(boolean earlierRound) {
    var racing =
        new ReviewResponse.Finding(
            "high",
            "medium",
            ANGULAR,
            10,
            "API token in the image is read by concurrent requests without a lock",
            "d",
            null,
            null);
    UnaryOperator<List<ReviewResponse.PreviousFindingStatus>> justified =
        statuses ->
            statuses.stream()
                .map(
                    status ->
                        new ReviewResponse.PreviousFindingStatus(
                            status.id(), "justified", "the reply explains it", status.key()))
                .toList();
    for (var model : List.of(REPORTS, SILENT, justified)) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .carried(racing, earlierRound)
              .reply(racing, "The server is single-threaded.");
      pullRequest.reviewedDiff =
          "diff --git a/srv/Pool.java b/srv/Pool.java\n"
              + "+++ b/srv/Pool.java\n"
              + "@@ -0,0 +1 @@\n"
              + "+var pool = Executors.newCachedThreadPool();\n";

      var replayed = pullRequest.next(model);

      assertOpen(replayed, racing);
      assertNotEquals(NOTE, replayed.statusOf(racing).note());
    }
  }

  /**
   * A model {@code resolved} the status screen lets stand, on a file that changed since the round
   * that raised the finding, keeps its status and the model's note: the stand-in rule closes only a
   * finding the round reports {@code unresolved} or not at all.
   */
  @Test
  void aModelResolvedTheScreenLetsStandKeepsItsStatusAndNote() {
    var quoted = withQuote(VET_BOARD_TOKEN, "ENV VET_BOARD_API_TOKEN=${API_TOKEN}");
    var pullRequest = new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(quoted, false);
    pullRequest.changes = (round, path) -> FileChange.CHANGED;

    var replayed =
        pullRequest.next(
            statuses ->
                List.of(
                    new ReviewResponse.PreviousFindingStatus(
                        1, "resolved", "fixed in the push", key(quoted))));

    assertEquals(
        List.of(new ReviewResult.PreviousFindingStatus(1, "resolved", "fixed in the push")),
        replayed.result().previousStatuses());
    assertEquals(1, replayed.result().resolvedPreviousCount());
  }

  /**
   * A finding whose quoted code left its changed file is superseded, as before, whatever the model
   * reports: the stand-in rule leaves a status that already closed it as it is.
   */
  @Test
  void aSupersededFindingStaysSuperseded() {
    var gone = withQuote(VET_BOARD_TOKEN, "ENV VET_BOARD_API_TOKEN=${OLD_API_TOKEN}");
    for (var model : MODELS) {
      var pullRequest = new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(gone, false);
      pullRequest.changes = (round, path) -> FileChange.CHANGED;

      var status = pullRequest.next(model).statusOf(gone);

      assertEquals("superseded", status.status(), status.toString());
      assertEquals(FollowUpAnalyzer.SUPERSEDED_NOTE, status.note());
    }
  }

  // --- A reply or a read the round cannot weigh holds the close ---

  /**
   * The write-access lookup failed this round, so it confirmed nobody, and an owner asks on the
   * finding's own thread to keep it open. An author whose association could hold write access
   * answers a finding for the stand-in rule whether or not the lookup confirmed them, so neither
   * writer closes it: holding is the safe direction.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aReplyTheLookupCouldNotConfirmFromAPossibleMaintainerHoldsTheFinding(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .carried(VET_BOARD_TOKEN, earlierRound)
              .reply(
                  VET_BOARD_TOKEN,
                  "Please keep this open: CI passes the production token into this build arg.");
      pullRequest.writers = VerifiedWriters.none();

      assertOpen(pullRequest.next(model), VET_BOARD_TOKEN);
    }
  }

  /**
   * The same with a clear or decline directive on the conversation the lookup could not confirm.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aDirectiveTheLookupCouldNotConfirmFromAPossibleMaintainerHoldsTheFinding(
      boolean earlierRound) {
    for (var directive : List.of("declined", "resolved")) {
      for (var model : MODELS) {
        var pullRequest =
            new PullRequest()
                .adds(ANGULAR, ANGULAR_LINES)
                .carried(VET_BOARD_TOKEN, earlierRound)
                .say(
                    "@thrillhousebot "
                        + directive
                        + " `angular/Dockerfile:10` — "
                        + VET_BOARD_TOKEN.title()
                        + "\nThe value comes from the deploy pipeline.");
        pullRequest.writers = VerifiedWriters.none();

        assertOpen(pullRequest.next(model), VET_BOARD_TOKEN);
      }
    }
  }

  /** A reply from an author whose association cannot hold write access answers nothing. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aReplyFromAnAuthorWhoCannotHoldWriteAccessDoesNotHoldTheClose(boolean earlierRound) {
    var contributor = new GitHubReviewClient.ReviewResponse.User("passer-by");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .carried(VET_BOARD_TOKEN, earlierRound)
              .reply(VET_BOARD_TOKEN, "This should stay open.", contributor, "CONTRIBUTOR");
      pullRequest.writers = VerifiedWriters.none();

      assertClosed(pullRequest, pullRequest.next(model), VET_BOARD_TOKEN, earlierRound);
    }
  }

  /**
   * A read of the inline comments that failed, or that stopped at the page limit, may have missed
   * the reply that answers a finding: neither writer closes anything on it.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void noFindingIsClosedOnAReadOfTheThreadsThatIsNotComplete(boolean earlierRound) {
    for (var failed : List.of(true, false)) {
      for (var model : MODELS) {
        var pullRequest =
            new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(VET_BOARD_TOKEN, earlierRound);
        pullRequest.inlineRead =
            read -> failed ? InlineComments.UNREAD : new InlineComments(read.comments(), false);

        assertOpen(pullRequest.next(model), VET_BOARD_TOKEN);
      }
    }
  }

  // --- The outcome does not depend on the model or the scan ---

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theOutcomeIsTheSameWhetherTheModelReportsTheFindingOrSaysNothing(boolean earlierRound) {
    var reported =
        new PullRequest()
            .adds(ANGULAR, ANGULAR_LINES)
            .carried(VET_BOARD_TOKEN, earlierRound)
            .next(REPORTS);
    var silent =
        new PullRequest()
            .adds(ANGULAR, ANGULAR_LINES)
            .carried(VET_BOARD_TOKEN, earlierRound)
            .next(SILENT);

    assertEquals(reported.statusOf(VET_BOARD_TOKEN), silent.statusOf(VET_BOARD_TOKEN));
    assertEquals(
        OpenSetInvariants.openSet(reported.result(), BlockingStrictness.BALANCED),
        OpenSetInvariants.openSet(silent.result(), BlockingStrictness.BALANCED));
    assertEquals(
        reported.result().resolvedPreviousCount(), silent.result().resolvedPreviousCount());
  }

  /**
   * A single-call answer that lists the finding twice as unresolved, under its key (#934's shape),
   * closes it once: one status, counted once and named once in the summary's closed list.
   */
  @Test
  void aFindingTheModelReportsTwiceIsClosedOnce() {
    var pullRequest =
        new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(VET_BOARD_TOKEN, false);

    var replayed = pullRequest.next(statuses -> List.of(statuses.get(0), statuses.get(0)));

    assertClosed(pullRequest, replayed, VET_BOARD_TOKEN, false);
    assertEquals(
        1,
        ClosedThisRound.render(replayed.result(), replayed.previous(), "abc1234", BOT)
            .lines()
            .filter(line -> line.contains("(`angular/Dockerfile:10`)"))
            .count());
  }

  /**
   * The rule is always on, and it only closes: with the scan off ({@link SecurityScan#disabled},
   * whose entropy bar no value reaches) the finding is closed as with the scan on, and no finding
   * and no other status is added.
   */
  @Test
  void theCloseRunsWithTheScanOffAndAddsNothing() {
    for (var scan :
        List.of(SecurityScan.disabled(), new SecurityScan(true, true, 3.5, List.of()))) {
      var pullRequest =
          new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(VET_BOARD_TOKEN, true);
      pullRequest.scan = scan;

      var replayed = pullRequest.next(REPORTS);

      assertClosed(pullRequest, replayed, VET_BOARD_TOKEN, true);
      assertTrue(replayed.result().findings().isEmpty(), "no finding is added");
      assertEquals(2, replayed.result().previousStatuses().size(), "the close and the other one");
      assertEquals("unresolved", replayed.statusOf(OTHER).status());
    }
  }

  // --- R3: a carried Dockerfile finding needs the copied variable's declaration in view ---

  /**
   * ThrillhouseBot-test#301's file changed by a pull request whose patch shows lines 9 to 11: the
   * declaration is in view, the lines above it are not, and an {@code ARG API_TOKEN} with a
   * written-out value could stand there.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingIsHeldWhenTheLinesAboveTheDeclarationAreOutOfView(boolean earlierRound) {
    assertHeld(ANGULAR_GAP_PATCH, VET_BOARD_TOKEN, earlierRound);
  }

  /**
   * A patch of ThrillhouseBot-test#301's file that shows lines 9 to 11: {@code ARG API_TOKEN}, the
   * {@code ENV} line that copies it, and the line below.
   */
  private static final String ANGULAR_GAP_PATCH =
      "@@ -9,3 +9,3 @@\n"
          + " ARG API_TOKEN\n"
          + "-ENV VET_BOARD_TOKEN=${API_TOKEN}\n"
          + "+ENV VET_BOARD_API_TOKEN=${API_TOKEN}\n"
          + " COPY --from=nginx:1.27-alpine /etc/nginx/mime.types /etc/nginx/mime.types\n";

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingIsHeldWhenTheDeclarationIsOutOfView(boolean earlierRound) {
    var patch =
        "@@ -10,2 +10,2 @@\n"
            + "-ENV VET_BOARD_TOKEN=${API_TOKEN}\n"
            + "+ENV VET_BOARD_API_TOKEN=${API_TOKEN}\n"
            + " COPY --from=nginx:1.27-alpine /etc/nginx/mime.types /etc/nginx/mime.types\n";
    assertHeld(patch, VET_BOARD_TOKEN, earlierRound);
  }

  /**
   * The declaration and every line above it are in view, but lines 4 to 19, between it and the line
   * that copies it, are not: a second {@code ARG API_TOKEN} with a written-out value could stand
   * there, and the copy would read that one. Every line down to the copy must be in view.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingIsHeldWhenLinesBetweenTheDeclarationAndTheCopyAreOutOfView(
      boolean earlierRound) {
    var patch =
        "@@ -1,3 +1,3 @@\n"
            + " FROM nginx:latest\n"
            + "-ARG BASE_URL\n"
            + "+ARG API_TOKEN\n"
            + " WORKDIR /srv\n"
            + "@@ -20,2 +20,2 @@\n"
            + "-ENV VET_BOARD_TOKEN=${API_TOKEN}\n"
            + "+ENV VET_BOARD_API_TOKEN=${API_TOKEN}\n"
            + " EXPOSE 80\n";
    var copied =
        new ReviewResponse.Finding(
            VET_BOARD_TOKEN.risk(),
            VET_BOARD_TOKEN.confidence(),
            ANGULAR,
            20,
            VET_BOARD_TOKEN.title(),
            VET_BOARD_TOKEN.description(),
            null,
            null);
    assertHeld(patch, copied, earlierRound);
  }

  /**
   * Line 9 declares another variable, and the declaration after the line that copies {@code
   * API_TOKEN} is no declaration of what that line copies: a carried finding is held. A new one is
   * screened as before (#926), as the released {@code ENV X_TOKEN=${X_TOKEN}} case with no
   * declaration in view is.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingIsHeldWhenTheFileDeclaresTheCopiedVariableNowhereAboveIt(
      boolean earlierRound) {
    var lines = withLine(ANGULAR_LINES, 9, "ARG CLINIC_ID");
    var declaredAfter = new String[lines.length + 1];
    System.arraycopy(lines, 0, declaredAfter, 0, lines.length);
    declaredAfter[lines.length] = "ARG API_TOKEN";
    var patch = added(declaredAfter);

    var asNew =
        SecurityScan.disabled()
            .withoutStandInSecrets(
                new ReviewResponse(List.of(VET_BOARD_TOKEN), List.of(), null),
                new DiffLineResolver(Map.of(ANGULAR, patch)));
    assertTrue(asNew.findings().isEmpty(), "a new finding is screened as before");
    assertHeld(patch, VET_BOARD_TOKEN, earlierRound);
  }

  private static void assertHeld(
      String patch, ReviewResponse.Finding finding, boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest = new PullRequest().patched(ANGULAR, patch).carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * The same patch, lines 9 to 11 of ThrillhouseBot-test#301's file, with the file at the head
   * commit readable: the rail reads the file as the copy check reads it, the head file, where
   * {@code ARG API_TOKEN} stands above the copy and every line above it is read, so the carried
   * finding is closed. The head file is read once for the round, whichever writer asks. Unreadable,
   * the finding is held.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnAModifiedDockerfileIsJudgedOnTheHeadFileAtAGap(boolean earlierRound) {
    for (var model : MODELS) {
      var reads = new AtomicInteger();
      var readable =
          new PullRequest()
              .patched(ANGULAR, ANGULAR_GAP_PATCH)
              .carried(VET_BOARD_TOKEN, earlierRound);
      readable.headFiles =
          path -> {
            reads.incrementAndGet();
            return ANGULAR.equals(path) ? Optional.of(List.of(ANGULAR_LINES)) : Optional.empty();
          };

      assertClosed(readable, readable.next(model), VET_BOARD_TOKEN, earlierRound);
      assertEquals(1, reads.get(), "the head file is read once");

      var unreadable =
          new PullRequest()
              .patched(ANGULAR, ANGULAR_GAP_PATCH)
              .carried(VET_BOARD_TOKEN, earlierRound);
      assertOpen(unreadable.next(model), VET_BOARD_TOKEN);
    }
  }

  /**
   * The rail reads the head file on the stand-in screen's own count of head reads ({@link
   * DiffLineResolver.HeadFiles#withOwnBudget}), not on presence's: with presence's reads used up,
   * the carried finding of the test above is still judged on the head file and closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingReadsTheHeadFileOnTheScreensOwnCount(boolean earlierRound) {
    DiffLineResolver.HeadFiles screen =
        path -> ANGULAR.equals(path) ? Optional.of(List.of(ANGULAR_LINES)) : Optional.empty();
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .patched(ANGULAR, ANGULAR_GAP_PATCH)
              .carried(VET_BOARD_TOKEN, earlierRound);
      pullRequest.headFiles =
          new DiffLineResolver.HeadFiles() {
            @Override
            public Optional<List<String>> lines(String path) {
              return Optional.empty();
            }

            @Override
            public DiffLineResolver.HeadFiles withOwnBudget() {
              return screen;
            }
          };

      assertClosed(pullRequest, pullRequest.next(model), VET_BOARD_TOKEN, earlierRound);
    }
  }

  /**
   * The rail takes for a declaration what the copy check reads: here an {@code ENV} that assigns
   * {@code API_TOKEN} second, after another key. The copy check follows it to a stand-in, and the
   * carried finding is closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aLineTheCopyCheckReadsForTheVariableDeclaresIt(boolean earlierRound) {
    var lines = withLine(ANGULAR_LINES, 9, "ENV NGINX_PORT=80 API_TOKEN=${VAULT_API_TOKEN}");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(ANGULAR, lines).carried(VET_BOARD_TOKEN, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), VET_BOARD_TOKEN, earlierRound);
    }
  }

  /**
   * And nothing else: {@code ARG API_TOKEN=} gives the argument an empty default, a line the copy
   * check reads no assignment on, so the rail does not take it for a declaration and the carried
   * finding is held.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aLineTheCopyCheckReadsNothingOnDeclaresNothing(boolean earlierRound) {
    var lines = withLine(ANGULAR_LINES, 9, "ARG API_TOKEN=");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(ANGULAR, lines).carried(VET_BOARD_TOKEN, earlierRound);

      assertOpen(pullRequest.next(model), VET_BOARD_TOKEN);
    }
  }

  /**
   * A line that reads {@code ARG API_TOKEN} inside another instruction, here a heredoc body, is no
   * build argument: only an instruction that is a bare {@code ARG} declares one, so the carried
   * finding is held.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aBareArgumentInsideAnotherInstructionDeclaresNothing(boolean earlierRound) {
    var copy =
        new ReviewResponse.Finding(
            VET_BOARD_TOKEN.risk(),
            VET_BOARD_TOKEN.confidence(),
            ANGULAR,
            5,
            VET_BOARD_TOKEN.title(),
            VET_BOARD_TOKEN.description(),
            null,
            null);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(
                  ANGULAR,
                  "FROM nginx:latest",
                  "RUN <<EOF",
                  "ARG API_TOKEN",
                  "EOF",
                  "ENV VET_BOARD_API_TOKEN=${API_TOKEN}")
              .carried(copy, earlierRound);

      assertOpen(pullRequest.next(model), copy);
    }
  }

  /**
   * The legacy {@code ENV API_TOKEN value} form writing a value out above the copy keeps the
   * finding, new or carried: the copy check reads the space form.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aValueTheLegacyEnvFormWritesOutKeepsTheFindingNewOrCarried(boolean earlierRound) {
    String[] lines = {
      "FROM nginx:latest",
      "ENV API_TOKEN " + fake.genericSecret(32),
      "ENV VET_BOARD_API_TOKEN=${API_TOKEN}",
      "EXPOSE 80"
    };
    var copy =
        new ReviewResponse.Finding(
            VET_BOARD_TOKEN.risk(),
            VET_BOARD_TOKEN.confidence(),
            ANGULAR,
            3,
            VET_BOARD_TOKEN.title(),
            VET_BOARD_TOKEN.description(),
            null,
            null);
    var asNew =
        SecurityScan.disabled()
            .withoutStandInSecrets(
                new ReviewResponse(List.of(copy), List.of(), null),
                new DiffLineResolver(Map.of(ANGULAR, added(lines))));
    assertEquals(List.of(copy), asNew.findings(), "a new finding is kept");

    for (var model : MODELS) {
      var pullRequest = new PullRequest().adds(ANGULAR, lines).carried(copy, earlierRound);

      assertOpen(pullRequest.next(model), copy);
    }
  }

  // --- The declaration rail in any file ---

  /**
   * A Dockerfile named with a qualifier is held to the rail as any file is: here lines 1 to 8 are
   * out of view.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnADockerfileProdIsHeldWhenTheLinesAboveTheCopyAreOutOfView(
      boolean earlierRound) {
    var path = "angular/Dockerfile-prod";
    var finding = on(path, 10, VET_BOARD_TOKEN.title());
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().patched(path, ANGULAR_GAP_PATCH).carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * A script that exports a copy of {@code API_TOKEN} on line 20, with lines 1 to 18 out of view: a
   * value written out for {@code API_TOKEN} could stand there, so the carried finding is held.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingInAScriptIsHeldWhenTheCopiedVariablesDeclarationIsOutOfView(
      boolean earlierRound) {
    var patch =
        "@@ -19,3 +19,3 @@\n"
            + " set -eu\n"
            + "-export DEPLOY_TOKEN=${API_TOKEN}\n"
            + "+export DEPLOY_API_TOKEN=${API_TOKEN}\n"
            + " ./deploy --target prod\n";
    var finding = on(DEPLOY_SCRIPT, 20, EXPORTED_TITLE);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().patched(DEPLOY_SCRIPT, patch).carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * The whole script in view, with {@code API_TOKEN} declared from a stand-in above the copy:
   * closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingInAScriptWhoseCopiedVariableIsDeclaredAboveIsClosed(boolean earlierRound) {
    var finding = on(DEPLOY_SCRIPT, 4, EXPORTED_TITLE);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(
                  DEPLOY_SCRIPT,
                  "#!/bin/sh",
                  "set -eu",
                  "API_TOKEN=\"${VAULT_API_TOKEN}\"",
                  "export DEPLOY_API_TOKEN=${API_TOKEN}",
                  "./deploy --target prod")
              .carried(finding, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), finding, earlierRound);
    }
  }

  /**
   * A workflow entry copying a plain {@code ${API_TOKEN}} no line of the file declares is held; a
   * {@code ${{ secrets.X }}} entry, which no file declares, is not (the job- and step-level tests
   * above).
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnAWorkflowEntryCopyingAPlainVariableNothingDeclaresIsHeld(
      boolean earlierRound) {
    var finding = on(DEPLOY_WORKFLOW, 6, DEPLOY_TITLE);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(DEPLOY_WORKFLOW, deployWorkflow("${API_TOKEN}"))
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * A {@code ${{ secrets.X }}} or {@code ${{ vars.X }}} reference exempts only the entry that reads
   * it: one in a comment beside a plain {@code ${API_TOKEN}} copy no line declares leaves that copy
   * to be declared, so the carried finding is held.
   */
  @ParameterizedTest
  @CsvSource({"secrets, true", "secrets, false", "vars, true", "vars, false"})
  void aReferenceTheEntryDoesNotReadExemptsNoCopy(String context, boolean earlierRound) {
    var finding = on(DEPLOY_WORKFLOW, 6, DEPLOY_TITLE);
    var value = "${API_TOKEN} # set from ${{ " + context + ".API_TOKEN }}";
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(DEPLOY_WORKFLOW, deployWorkflow(value))
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * A {@code ${{ env.API_TOKEN }}} entry copies {@code API_TOKEN} as a shell reference does, and no
   * line above declares it: the carried finding is held.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnAnEnvReferenceNothingDeclaresIsHeld(boolean earlierRound) {
    var finding = on(DEPLOY_WORKFLOW, 6, DEPLOY_TITLE);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(DEPLOY_WORKFLOW, deployWorkflow("${{ env.API_TOKEN }}"))
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * The same entry under a workflow {@code env:} that declares {@code API_TOKEN} from a secret:
   * closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnAnEnvReferenceTheWorkflowDeclaresIsClosed(boolean earlierRound) {
    var finding = on(DEPLOY_WORKFLOW, 8, DEPLOY_TITLE);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(
                  DEPLOY_WORKFLOW,
                  "name: deploy",
                  "on: push",
                  "env:",
                  "  API_TOKEN: ${{ secrets.API_TOKEN }}",
                  "jobs:",
                  "  deploy:",
                  "    runs-on: ubuntu-latest",
                  "    env:",
                  "      DEPLOY_API_TOKEN: ${{ env.API_TOKEN }}",
                  "    steps:",
                  "      - run: ./deploy.sh")
              .carried(finding, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), finding, earlierRound);
    }
  }

  private static final String DEPLOY_WORKFLOW = ".github/workflows/deploy.yml";

  private static final String DEPLOY_TITLE = "DEPLOY_API_TOKEN secret is exported to every step";

  /**
   * A workflow whose one job's {@code env:} key, on line 6, sets {@code DEPLOY_API_TOKEN} to {@code
   * value} on line 7.
   */
  private static String[] deployWorkflow(String value) {
    return new String[] {
      "name: deploy",
      "on: push",
      "jobs:",
      "  deploy:",
      "    runs-on: ubuntu-latest",
      "    env:",
      "      DEPLOY_API_TOKEN: " + value,
      "    steps:",
      "      - run: ./deploy.sh"
    };
  }

  /**
   * A workflow whose deploy job copies {@code X} into {@code X_TOKEN} on line 13, below a step of
   * another job that sets {@code X} from a secret, changed by a patch that shows lines 1 to 19 of a
   * longer file, with the file at the head commit unreadable. YAML keys come in any order, so the
   * workflow's {@code env:} can follow its {@code jobs:} and write {@code X} out below the copy,
   * past the lines read, and the copy check follows a {@code ${{ secrets.X }}} entry to such a
   * value as it follows {@code ${X}}: the carried finding is held.
   */
  @ParameterizedTest
  @CsvSource({
    "'${{ env.X }}', true",
    "'${{ env.X }}', false",
    "'${X}', true",
    "'${X}', false",
    "'${{ secrets.X }}', true",
    "'${{ secrets.X }}', false"
  })
  void aCarriedFindingInAWorkflowIsHeldWhenTheFileIsNotReadWhole(
      String copy, boolean earlierRound) {
    var finding = on(SPLIT_WORKFLOW, 12, SPLIT_TITLE);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .patched(SPLIT_WORKFLOW, splitWorkflowPatch(copy))
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /** The same patch, with the head file readable and writing {@code X} out below the copy: held. */
  @ParameterizedTest
  @CsvSource({
    "'${{ env.X }}', true",
    "'${{ env.X }}', false",
    "'${X}', true",
    "'${X}', false",
    "'${{ secrets.X }}', true",
    "'${{ secrets.X }}', false"
  })
  void aCarriedFindingInAWorkflowIsHeldWhenTheHeadFileWritesTheValueOutBelowTheCopy(
      String copy, boolean earlierRound) {
    var finding = on(SPLIT_WORKFLOW, 12, SPLIT_TITLE);
    var head = splitWorkflowFile(copy, "env:", "  X: " + fake.genericSecret(32));
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .patched(SPLIT_WORKFLOW, splitWorkflowPatch(copy))
              .carried(finding, earlierRound);
      pullRequest.headFiles = path -> Optional.of(head);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * The same patch, with the head file readable and writing no value out: the file is read whole,
   * {@code X} is declared above the copy where it must be, and the carried finding is closed.
   */
  @ParameterizedTest
  @CsvSource({
    "'${{ env.X }}', true",
    "'${{ env.X }}', false",
    "'${X}', true",
    "'${X}', false",
    "'${{ secrets.X }}', true",
    "'${{ secrets.X }}', false"
  })
  void aCarriedFindingInAWorkflowReadWholeAtTheHeadCommitIsClosed(
      String copy, boolean earlierRound) {
    var finding = on(SPLIT_WORKFLOW, 12, SPLIT_TITLE);
    var head = splitWorkflowFile(copy, "env:", "  LOG_LEVEL: debug");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .patched(SPLIT_WORKFLOW, splitWorkflowPatch(copy))
              .carried(finding, earlierRound);
      pullRequest.headFiles = path -> Optional.of(head);

      assertClosed(pullRequest, pullRequest.next(model), finding, earlierRound);
    }
  }

  /**
   * The same patch with the head file unreadable, where the deploy job's entry copies no variable:
   * a configuration variable, whose value no file holds, or a placeholder. The copy check follows
   * nothing past the lines read, but a workflow neither the diff nor the head commit shows whole
   * may be one that {@code pull_request_target} or {@code workflow_run} starts ({@link
   * UntrustedTriggers}), so the screen keeps a finding on it, and the carried finding is held.
   */
  @ParameterizedTest
  @CsvSource({
    "'${{ vars.X }}', true",
    "'${{ vars.X }}', false",
    "changeme, true",
    "changeme, false"
  })
  void aCarriedFindingInAWorkflowNotReadWholeIsHeldThoughItsEntryCopiesNothing(
      String entry, boolean earlierRound) {
    var finding = on(SPLIT_WORKFLOW, 12, SPLIT_TITLE);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .patched(SPLIT_WORKFLOW, splitWorkflowPatch(entry))
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * Outside a workflow and a Dockerfile, a patch that shows only the top of a script, with the head
   * file unreadable: an entry that copies no variable, a placeholder, leaves nothing the copy check
   * follows past the lines read, so the file need not be read whole and the carried finding is
   * closed; one that copies a variable needs the whole file, and the finding is held.
   */
  @ParameterizedTest
  @CsvSource({"changeme, true, true", "changeme, false, true", "'${SOURCE}', true, false"})
  void aCarriedFindingInAScriptShownInPartNeedsTheWholeFileOnlyForACopy(
      String value, boolean earlierRound, boolean closes) {
    // Three lines of context after the change: the file may run on past them.
    var patch =
        "@@ -1,5 +1,5 @@\n"
            + " #!/bin/sh\n"
            + "-export API_TOKEN=\n"
            + "+export API_TOKEN="
            + value
            + "\n"
            + " ./build.sh\n"
            + " ./test.sh\n"
            + " ./deploy.sh\n";
    var finding = on(DEPLOY_SCRIPT, 2, "API_TOKEN secret is exposed in the deploy script");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().patched(DEPLOY_SCRIPT, patch).carried(finding, earlierRound);
      var replayed = pullRequest.next(model);
      if (closes) {
        assertClosed(pullRequest, replayed, finding, earlierRound);
      } else {
        assertOpen(replayed, finding);
      }
    }
  }

  /**
   * A Dockerfile keeps the reading down to the copy, since an {@code ARG} or {@code ENV} that
   * writes {@code API_TOKEN} out comes before the line that uses it: a patch that shows lines 1 to
   * 13 of ThrillhouseBot-test#301's file, with the head file unreadable, holds every such line, and
   * the carried finding is closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnADockerfileIsJudgedOnTheLinesDownToTheCopy(boolean earlierRound) {
    var patch = new StringBuilder("@@ -1,13 +1,13 @@\n");
    for (int number = 1; number <= 13; number++) {
      if (number == 10) {
        patch.append("-ENV VET_BOARD_TOKEN=${API_TOKEN}\n+");
      } else {
        patch.append(' ');
      }
      patch.append(ANGULAR_LINES[number - 1]).append('\n');
    }
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .patched(ANGULAR, patch.toString())
              .carried(VET_BOARD_TOKEN, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), VET_BOARD_TOKEN, earlierRound);
    }
  }

  /**
   * A properties file, where a later definition wins, and a shell script whose copy sits in a
   * function, whose body runs after the lines below it: in either a value written out below the
   * copy, past the lines a patch shows, is the one used. With the file at the head commit
   * unreadable, the carried finding is held.
   */
  @ParameterizedTest
  @CsvSource({
    "config/application.properties, 3, true",
    "config/application.properties, 3, false",
    "scripts/deploy.sh, 4, true",
    "scripts/deploy.sh, 4, false"
  })
  void aCarriedFindingOutsideADockerfileIsHeldWhenTheFileIsNotReadWhole(
      String path, int copyLine, boolean earlierRound) {
    var finding = on(path, copyLine, EXPORTED_TITLE);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .patched(path, orderFreePatch(path, copyLine))
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * The same patches, with the head file readable and writing no value out: the file is read whole,
   * {@code API_TOKEN} is declared above the copy, and the carried finding is closed.
   */
  @ParameterizedTest
  @CsvSource({
    "config/application.properties, 3, true",
    "config/application.properties, 3, false",
    "scripts/deploy.sh, 4, true",
    "scripts/deploy.sh, 4, false"
  })
  void aCarriedFindingOutsideADockerfileReadWholeAtTheHeadCommitIsClosed(
      String path, int copyLine, boolean earlierRound) {
    var finding = on(path, copyLine, EXPORTED_TITLE);
    var head = new ArrayList<>(orderFreeLines(path));
    head.add(path.endsWith(".sh") ? "deploy" : "deploy.owner=platform");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .patched(path, orderFreePatch(path, copyLine))
              .carried(finding, earlierRound);
      pullRequest.headFiles = file -> Optional.of(head);

      assertClosed(pullRequest, pullRequest.next(model), finding, earlierRound);
    }
  }

  /**
   * The first seven lines of {@code path}: a properties file that copies {@code API_TOKEN} into a
   * credential-named key on line 3, or a shell script that does on line 4, inside a function, each
   * below a line that declares {@code API_TOKEN} from a stand-in.
   */
  private static List<String> orderFreeLines(String path) {
    return path.endsWith(".sh")
        ? List.of(
            "#!/bin/sh",
            "API_TOKEN=\"${VAULT_API_TOKEN}\"",
            "deploy() {",
            "  export DEPLOY_API_TOKEN=${API_TOKEN}",
            "  ./deploy --target prod",
            "}",
            "set -eu")
        : List.of(
            "app.name=deploy",
            "API_TOKEN=${VAULT_API_TOKEN}",
            "deploy.api-token=${API_TOKEN}",
            "deploy.target=prod",
            "deploy.region=eu",
            "deploy.retries=3",
            "deploy.timeout=30");
  }

  /**
   * A patch of {@code path} that changes the copy on line {@code copyLine} and shows lines 1 to 7,
   * not the lines after them.
   */
  private static String orderFreePatch(String path, int copyLine) {
    var lines = orderFreeLines(path);
    var patch = new StringBuilder("@@ -1,7 +1,7 @@\n");
    for (int number = 1; number <= lines.size(); number++) {
      var text = lines.get(number - 1);
      if (number == copyLine) {
        patch.append('-').append(text.replace("${API_TOKEN}", "${TOKEN}")).append("\n+");
      } else {
        patch.append(' ');
      }
      patch.append(text).append('\n');
    }
    return patch.toString();
  }

  /**
   * A carried finding on a bare {@code ARG NPM_TOKEN} whose stage copies it into {@code NPM_TOKEN}
   * and builds a header on it ({@code ENV AUTH="Bearer $NPM_TOKEN"}) rather than copying it: the
   * key built on the argument keeps the finding, as it keeps a new one, so the carried finding is
   * held. Without the header line it is closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingWhoseArgumentAKeyIsBuiltOnIsHeld(boolean earlierRound) {
    var finding = on(NPM_IMAGE, 2, "NPM token build argument is baked into the image");
    for (var model : MODELS) {
      var built =
          new PullRequest()
              .adds(
                  NPM_IMAGE,
                  "FROM node:22-alpine",
                  "ARG NPM_TOKEN",
                  "ENV NPM_TOKEN=${NPM_TOKEN}",
                  "ENV AUTH=\"Bearer $NPM_TOKEN\"")
              .carried(finding, earlierRound);
      assertOpen(built.next(model), finding);

      var copied =
          new PullRequest()
              .adds(NPM_IMAGE, "FROM node:22-alpine", "ARG NPM_TOKEN", "ENV NPM_TOKEN=${NPM_TOKEN}")
              .carried(finding, earlierRound);
      assertClosed(copied, copied.next(model), finding, earlierRound);
    }
  }

  private static final String NPM_IMAGE = "node/Dockerfile";

  /**
   * A key that copies a variable of its own name declares nothing for that copy: with no {@code ARG
   * RAIL_API_TOKEN} anywhere, the value comes from where the file does not show, and the carried
   * finding is held.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCopyOfAVariableOfItsOwnNameDeclaresNothing(boolean earlierRound) {
    var finding = on(DOCKERFILE_PATH, 2, "RAIL_API_TOKEN is baked into the image");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(DOCKERFILE_PATH, "FROM alpine:3.20", "ENV RAIL_API_TOKEN=${RAIL_API_TOKEN}")
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * One line copying two variables, of which an {@code ARG} declares only the first: every variable
   * a line copies must be declared, so the carried finding is held.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void everyVariableALineCopiesMustBeDeclared(boolean earlierRound) {
    var finding = on(DOCKERFILE_PATH, 3, "A_API_TOKEN is baked into the image");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(
                  DOCKERFILE_PATH,
                  "FROM alpine:3.20",
                  "ARG API_TOKEN",
                  "ENV A_API_TOKEN=${API_TOKEN} B_API_TOKEN=${OTHER_TOKEN}")
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * A variable declared above the copy and again below it is declared: the first declaration is the
   * one above, and the carried finding is closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aVariableDeclaredAboveAndAgainBelowIsDeclared(boolean earlierRound) {
    var finding = on(DOCKERFILE_PATH, 3, "API_TOKEN is baked into the image");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(
                  DOCKERFILE_PATH,
                  "FROM alpine:3.20",
                  "ARG API_TOKEN",
                  "ENV APP_API_TOKEN=${API_TOKEN}",
                  "FROM alpine:3.20 AS second",
                  "ARG API_TOKEN")
              .carried(finding, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), finding, earlierRound);
    }
  }

  /**
   * A patch that shows lines 1 to 6 of a longer Dockerfile, the copy on line 6, the last line in
   * view, with the head file unreadable: every line down to the copy is read, so the carried
   * finding is closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCopyOnTheLastLineInViewIsReadDownTo(boolean earlierRound) {
    var patch =
        "@@ -1,6 +1,6 @@\n"
            + " FROM alpine:3.20\n"
            + " ARG API_TOKEN\n"
            + "-RUN echo one\n"
            + "+RUN echo first\n"
            + " RUN echo two\n"
            + " RUN echo three\n"
            + " ENV APP_API_TOKEN=${API_TOKEN}\n";
    var finding = on(DOCKERFILE_PATH, 6, "API_TOKEN is baked into the image");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().patched(DOCKERFILE_PATH, patch).carried(finding, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), finding, earlierRound);
    }
  }

  private static final String DOCKERFILE_PATH = "app/Dockerfile";

  private static final String SPLIT_WORKFLOW = ".github/workflows/release.yml";

  private static final String SPLIT_TITLE = "X_TOKEN secret is exported to every step";

  /**
   * The first 19 lines of the release workflow, whose deploy job's {@code env:} key, on line 12,
   * sets {@code X_TOKEN} to {@code copy} on line 13, followed by {@code rest}.
   */
  private static List<String> splitWorkflowFile(String copy, String... rest) {
    var lines =
        new ArrayList<>(
            List.of(
                "name: release",
                "on: push",
                "jobs:",
                "  build:",
                "    runs-on: ubuntu-latest",
                "    steps:",
                "      - run: ./build.sh",
                "        env:",
                "          X: ${{ secrets.X }}",
                "  deploy:",
                "    runs-on: ubuntu-latest",
                "    env:",
                "      X_TOKEN: " + copy,
                "    steps:",
                "      - run: ./deploy.sh",
                "  notify:",
                "    runs-on: ubuntu-latest",
                "    steps:",
                "      - run: ./notify.sh"));
    lines.addAll(List.of(rest));
    return lines;
  }

  /**
   * A patch of the release workflow that changes line 13 to set {@code X_TOKEN} to {@code copy} and
   * shows lines 1 to 19, not the lines after them.
   */
  private static String splitWorkflowPatch(String copy) {
    var patch = new StringBuilder("@@ -1,19 +1,19 @@\n");
    var lines = splitWorkflowFile(copy);
    for (int number = 1; number <= lines.size(); number++) {
      if (number == 13) {
        patch.append("-      X_TOKEN: ${{ secrets.X_TOKEN }}\n");
        patch.append('+');
      } else {
        patch.append(' ');
      }
      patch.append(lines.get(number - 1)).append('\n');
    }
    return patch.toString();
  }

  private static final String DEPLOY_SCRIPT = "scripts/deploy.sh";

  private static final String EXPORTED_TITLE =
      "API_TOKEN secret is exported to every child process";

  /**
   * A high finding on {@code path:line} under {@code title}, with a description of two secret
   * words.
   */
  private static ReviewResponse.Finding on(String path, int line, String title) {
    return new ReviewResponse.Finding(
        "high",
        "medium",
        path,
        line,
        title,
        "The secret token reaches every process the step starts.",
        null,
        null);
  }

  /**
   * A carried finding is read on its own file only, as a new one is: one raised on {@code
   * svc/Dockerfile}, which the pull request now removes beside {@code x/svc/Dockerfile}, resolves
   * to that file, whose lines are not the finding's, so they do not close it.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingIsReadOnItsOwnFileOnly(boolean earlierRound) {
    var finding =
        new ReviewResponse.Finding(
            "high",
            "medium",
            "svc/Dockerfile",
            2,
            "API token passed as build ARG is persisted in image metadata",
            "d",
            null,
            null);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .patched("svc/Dockerfile", "@@ -1,2 +0,0 @@\n-FROM alpine:3.20\n-ARG API_TOKEN\n")
              .adds(
                  "x/svc/Dockerfile",
                  "FROM alpine:3.20",
                  "ARG API_TOKEN",
                  "ENV API_TOKEN=${API_TOKEN}")
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  // --- R4: a carried finding's line is trusted only where it was raised ---

  /**
   * The line a carried finding cites is read when its file is unchanged since the round that raised
   * it, or when its quote is located on a run of lines holding that line; a quote located above or
   * below it, or none, leaves a changed file's line unread.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          UNCHANGED |                                       | true
          CHANGED   |                                       | false
          UNKNOWN   | ENV VET_BOARD_API_TOKEN=${API_TOKEN}  | true
          CHANGED   | ARG API_TOKEN                         | false
          CHANGED   | COPY --from=nginx:1.27-alpine /etc/nginx/mime.types /etc/nginx/mime.types | false
          CHANGED   | USER root                             | false
          CHANGED   | ARG API_TOKEN\\nENV VET_BOARD_API_TOKEN=${API_TOKEN} | true
          """)
  void aCarriedFindingsLineIsReadOnlyWhereItWasRaised(
      FileChange change, String quote, boolean read) {
    var resolver =
        new DiffLineResolver(
            Map.of(ANGULAR, added(ANGULAR_LINES)),
            List.of(ANGULAR),
            DiffLineResolver.HeadFiles.NONE,
            (round, path) -> change);

    var finding = withQuote(VET_BOARD_TOKEN, quote == null ? null : quote.replace("\\n", "\n"));

    assertEquals(read, StandInLines.of(finding, resolver).citedAsRaised(finding, 0, resolver));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingOnAFileThatChangedSinceItWasRaisedIsHeldWithoutAQuoteThatPlacesIt(
      boolean earlierRound) {
    for (var change : List.of(FileChange.CHANGED, FileChange.UNKNOWN)) {
      for (var model : MODELS) {
        var pullRequest =
            new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(VET_BOARD_TOKEN, earlierRound);
        pullRequest.changes = (round, path) -> change;

        assertOpen(pullRequest.next(model), VET_BOARD_TOKEN);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingOnAFileThatChangedIsClosedWhenItsQuoteIsStillOnItsLine(boolean earlierRound) {
    var quoted = withQuote(VET_BOARD_TOKEN, "ENV VET_BOARD_API_TOKEN=${API_TOKEN}");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(quoted, earlierRound);
      pullRequest.changes = (round, path) -> FileChange.CHANGED;

      assertClosed(pullRequest, pullRequest.next(model), quoted, earlierRound);
    }
  }

  /**
   * The finding was raised on line 10 when it wrote the token out. Since then the line became the
   * stand-in and the written-out value moved to line 12, where the finding's quote is: line 10 is
   * not the line the finding was raised on, so it is not read for it.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingOnAFileThatChangedIsHeldWhenItsQuoteMovedOffItsLine(boolean earlierRound) {
    var written = "ENV VET_BOARD_API_TOKEN=" + fake.genericSecret(32);
    var lines = new String[ANGULAR_LINES.length + 1];
    System.arraycopy(ANGULAR_LINES, 0, lines, 0, 11);
    lines[11] = written;
    System.arraycopy(ANGULAR_LINES, 11, lines, 12, ANGULAR_LINES.length - 11);
    var raised =
        new ReviewResponse.Finding(
            "high",
            "high",
            ANGULAR,
            10,
            "Hardcoded API token is baked into the image",
            "The ENV line writes the credential out.",
            written,
            null);
    for (var model : MODELS) {
      var pullRequest = new PullRequest().adds(ANGULAR, lines).carried(raised, earlierRound);
      pullRequest.changes = (round, path) -> FileChange.CHANGED;

      assertOpen(pullRequest.next(model), raised);
    }
  }

  /**
   * The finding was raised on the deploy job's {@code env:} key on line 6, quoting that key alone,
   * when the next line wrote the token out. A push has since added a lint job above it: line 6 is
   * now the lint job's {@code env:} key, whose entry reads a secret, and the deploy job's block
   * with the written-out token moved down. The quote stands on both keys, so which of them the
   * finding was raised on is not known, and on a changed or unknown file the carried finding is
   * held.
   */
  @ParameterizedTest
  @CsvSource({"CHANGED, true", "CHANGED, false", "UNKNOWN, true", "UNKNOWN, false"})
  void aCarriedFindingWhoseQuoteStandsTwiceInTheFileIsHeld(
      FileChange change, boolean earlierRound) {
    var lines =
        new String[] {
          "name: deploy",
          "on: push",
          "jobs:",
          "  lint:",
          "    runs-on: ubuntu-latest",
          "    env:",
          "      LINT_TOKEN: ${{ secrets.LINT_TOKEN }}",
          "    steps:",
          "      - run: npm run lint",
          "  deploy:",
          "    runs-on: ubuntu-latest",
          "    env:",
          "      API_TOKEN: " + fake.genericSecret(32),
          "    steps:",
          "      - run: ./deploy.sh"
        };
    var finding =
        withQuote(on(DEPLOY_WORKFLOW, 6, "Hardcoded API token in the workflow env"), "    env:");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(DEPLOY_WORKFLOW, lines).carried(finding, earlierRound);
      pullRequest.changes = (round, path) -> change;

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * The same two keys the other way round: the deploy job's {@code env:} key on line 6 writes the
   * token out, and the lint job's on line 12 reads a secret. The finding, quoting {@code env:}
   * alone, cites line 12: the later of the two runs holds its line, but the quote stands on the
   * earlier one as well, so which key it was raised on is not known, and on a changed or unknown
   * file the carried finding is held.
   */
  @ParameterizedTest
  @CsvSource({"CHANGED, true", "CHANGED, false", "UNKNOWN, true", "UNKNOWN, false"})
  void aCarriedFindingOnTheLaterOfTwoRunsOfItsQuoteIsHeld(FileChange change, boolean earlierRound) {
    var lines =
        new String[] {
          "name: deploy",
          "on: push",
          "jobs:",
          "  deploy:",
          "    runs-on: ubuntu-latest",
          "    env:",
          "      API_TOKEN: " + fake.genericSecret(32),
          "    steps:",
          "      - run: ./deploy.sh",
          "  lint:",
          "    runs-on: ubuntu-latest",
          "    env:",
          "      LINT_TOKEN: ${{ secrets.LINT_TOKEN }}",
          "    steps:",
          "      - run: npm run lint"
        };
    var finding =
        withQuote(on(DEPLOY_WORKFLOW, 12, "Hardcoded API token in the workflow env"), "    env:");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(DEPLOY_WORKFLOW, lines).carried(finding, earlierRound);
      pullRequest.changes = (round, path) -> change;

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * A line the carried finding reads, its own included, gives a credential-named key a value from a
   * source the screen does not follow ({@link SecretScanner.Assignment#unfollowed}): a workflow
   * input, whose default can write the credential out, or a command, there or in a variable the key
   * copies. The line does not show what the value is, so the finding is held, though a new finding
   * on its own line is dropped. With a secret or a placeholder in its place, the same finding is
   * closed.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = ';',
      value = {
        ".github/workflows/deploy.yml; 'name: deploy|on:|  workflow_dispatch:|    inputs:|"
            + "      api_token:|        default: changeme|jobs:|  deploy:|"
            + "    runs-on: ubuntu-latest|    env:|      API_TOKEN: {v}|    steps:|"
            + "      - run: ./deploy.sh'; 11; '${{ inputs.api_token }}'; '${{ secrets.API_TOKEN }}'",
        ".github/workflows/deploy.yml; 'name: deploy|on:|  workflow_dispatch:|    inputs:|"
            + "      api_token:|        default: changeme|jobs:|  deploy:|"
            + "    runs-on: ubuntu-latest|    env:|      API_TOKEN: {v}|    steps:|"
            + "      - run: ./deploy.sh'; 10; '${{ inputs.api_token }}'; '${{ secrets.API_TOKEN }}'",
        "scripts/deploy.sh; '#!/bin/sh|export API_TOKEN={v}|./deploy.sh'; 2;"
            + " '$(cat /run/secrets/api_token)'; changeme",
        "scripts/deploy.sh; '#!/bin/sh|export API_TOKEN={v}|./deploy.sh'; 2;"
            + " '`cat /run/secrets/api_token`'; changeme",
        "scripts/deploy.sh; '#!/bin/sh|SOURCE={v}|export API_TOKEN=${SOURCE}|./deploy.sh'; 3;"
            + " '$(cat /run/secrets/api_token)'; changeme"
      })
  void aCarriedFindingOnALineReadingAnUnfollowedSourceIsHeld(
      String path, String lines, int line, String unfollowed, String standIn) {
    var finding = on(path, line, "API_TOKEN secret is exposed in " + path);
    for (boolean earlierRound : new boolean[] {true, false}) {
      for (var model : MODELS) {
        var held =
            new PullRequest()
                .adds(path, lines.replace("{v}", unfollowed).split("\\|"))
                .carried(finding, earlierRound);
        assertOpen(held.next(model), finding);

        var closed =
            new PullRequest()
                .adds(path, lines.replace("{v}", standIn).split("\\|"))
                .carried(finding, earlierRound);
        assertClosed(closed, closed.next(model), finding, earlierRound);
      }
    }
  }

  /**
   * A key that is not credential-named takes its value from a source the screen does not follow,
   * beside or on the line that gives the credential a stand-in: a run number, or the date. It says
   * nothing about the credential's value, so the carried finding is closed.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = ';',
      value = {
        ".github/workflows/deploy.yml; 'name: deploy|on: push|jobs:|  deploy:|"
            + "    runs-on: ubuntu-latest|    env:|      RUN_ID: ${{ github.run_id }}|"
            + "      API_TOKEN: ${{ secrets.API_TOKEN }}|    steps:|      - run: ./deploy.sh'; 6",
        ".github/workflows/deploy.yml; 'name: deploy|on: push|jobs:|  deploy:|"
            + "    runs-on: ubuntu-latest|    env:|      RUN_ID: ${{ github.run_id }}|"
            + "      API_TOKEN: ${{ secrets.API_TOKEN }}|    steps:|      - run: ./deploy.sh'; 8",
        "scripts/deploy.sh; '#!/bin/sh|DEBUG=$(date) export API_TOKEN=changeme|./deploy.sh'; 2"
      })
  void aCarriedFindingBesideAnUnfollowedValueOfAnotherKeyIsClosed(
      String path, String lines, int line) {
    var finding = on(path, line, "API_TOKEN secret is exposed in " + path);
    for (boolean earlierRound : new boolean[] {true, false}) {
      for (var model : MODELS) {
        var pullRequest =
            new PullRequest().adds(path, lines.split("\\|")).carried(finding, earlierRound);
        assertClosed(pullRequest, pullRequest.next(model), finding, earlierRound);
      }
    }
  }

  /**
   * A workflow that {@code pull_request_target} or {@code workflow_run} can start runs with the
   * repository's secrets on code a pull request brings: a carried finding on it is held, as a new
   * one is kept. The same workflow started on a push closes it.
   */
  @ParameterizedTest
  @CsvSource({"pull_request_target, true", "pull_request_target, false", "workflow_run, true"})
  void aCarriedFindingOnAWorkflowAnUntrustedEventStartsIsHeld(String event, boolean earlierRound) {
    var path = ".github/workflows/ci.yml";
    var finding = on(path, 8, "X_TOKEN secret is exposed to the test job");
    for (var model : MODELS) {
      var held = new PullRequest().adds(path, ciWorkflow(event)).carried(finding, earlierRound);
      assertOpen(held.next(model), finding);

      var closed = new PullRequest().adds(path, ciWorkflow("push")).carried(finding, earlierRound);
      assertClosed(closed, closed.next(model), finding, earlierRound);
    }
  }

  /** A workflow {@code event} starts, whose job's {@code env:} maps a secret on line 8. */
  private static String[] ciWorkflow(String event) {
    return new String[] {
      "name: ci",
      "on:",
      "  " + event + ":",
      "jobs:",
      "  test:",
      "    runs-on: ubuntu-latest",
      "    env:",
      "      X_TOKEN: ${{ secrets.X_TOKEN }}",
      "    steps:",
      "      - run: npm test"
    };
  }

  /**
   * A Dockerfile whose lines run past what the screen judges of one file ({@link
   * StandInFile#JUDGED_CHARACTERS}): the rail needs every line above the copy and does not read
   * them past the budget, so the carried finding is held, though a new one, which the copy check
   * reads whole up to {@link StandInFile#WHOLE_FILE_CHARACTERS}, is dropped. Within the budget, the
   * same file closes it.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnAFileOverTheJudgingBudgetIsHeld(boolean earlierRound) {
    var over = budgetDockerfile(OVER_BUDGET_FILLER, "ENV X_TOKEN=${API_TOKEN}");
    var under = budgetDockerfile(UNDER_BUDGET_FILLER, "ENV X_TOKEN=${API_TOKEN}");
    var overFinding = on(DOCKERFILE_PATH, over.length, "API_TOKEN secret is baked into the image");
    var underFinding =
        on(DOCKERFILE_PATH, under.length, "API_TOKEN secret is baked into the image");
    var scan = new SecurityScan(true, true, 3.5, List.of());
    assertTrue(
        scan.reportsStandInSecret(
            overFinding, StandInThreadsCostTest.resolver(DOCKERFILE_PATH, List.of(over))),
        "a new finding is dropped");
    for (var model : MODELS) {
      var held = new PullRequest().adds(DOCKERFILE_PATH, over).carried(overFinding, earlierRound);
      assertOpen(held.next(model), overFinding);

      var closed =
          new PullRequest().adds(DOCKERFILE_PATH, under).carried(underFinding, earlierRound);
      assertClosed(closed, closed.next(model), underFinding, earlierRound);
    }
  }

  /**
   * On a changed file, the quote is counted over the whole file only within the budget: past it,
   * whether it stands once is not read, and the carried finding is held. Within it, the quote
   * stands once on its line and the finding is closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingsQuoteIsCountedOnlyWithinTheJudgingBudget(boolean earlierRound) {
    var quote = "ENV API_TOKEN=changeme";
    var over = budgetDockerfile(OVER_BUDGET_FILLER, quote);
    var under = budgetDockerfile(UNDER_BUDGET_FILLER, quote);
    var overFinding =
        withQuote(
            on(DOCKERFILE_PATH, over.length, "API_TOKEN secret is baked into the image"), quote);
    var underFinding =
        withQuote(
            on(DOCKERFILE_PATH, under.length, "API_TOKEN secret is baked into the image"), quote);
    for (var model : MODELS) {
      var held = new PullRequest().adds(DOCKERFILE_PATH, over).carried(overFinding, earlierRound);
      held.changes = (round, path) -> FileChange.CHANGED;
      assertOpen(held.next(model), overFinding);

      var closed =
          new PullRequest().adds(DOCKERFILE_PATH, under).carried(underFinding, earlierRound);
      closed.changes = (round, path) -> FileChange.CHANGED;
      assertClosed(closed, closed.next(model), underFinding, earlierRound);
    }
  }

  /** Filler lines that take a Dockerfile past {@link StandInFile#JUDGED_CHARACTERS}. */
  private static final int OVER_BUDGET_FILLER = 1400;

  /** Filler lines that keep a Dockerfile within {@link StandInFile#JUDGED_CHARACTERS}. */
  private static final int UNDER_BUDGET_FILLER = 1000;

  /**
   * A Dockerfile that declares {@code ARG API_TOKEN} on line 2, then holds {@code filler} lines of
   * about a hundred characters, and ends on {@code last}.
   */
  private static String[] budgetDockerfile(int filler, String last) {
    var lines = new ArrayList<String>(List.of("FROM alpine:3.20", "ARG API_TOKEN"));
    for (int i = 0; i < filler; i++) {
      lines.add("RUN echo " + "f".repeat(90) + i);
    }
    lines.add(last);
    return lines.toArray(String[]::new);
  }

  /**
   * On a changed file whose head file cannot be read, a patch that shows lines 1 to 13 does not
   * tell how often the quote stands in the file: the carried finding is held even though its quote
   * stands on its line there.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnAChangedFileNotReadWholeIsHeld(boolean earlierRound) {
    var quoted = withQuote(VET_BOARD_TOKEN, "ENV VET_BOARD_API_TOKEN=${API_TOKEN}");
    var patch = new StringBuilder("@@ -1,13 +1,13 @@\n");
    for (int number = 1; number <= 13; number++) {
      if (number == 10) {
        patch.append("-ENV VET_BOARD_TOKEN=${API_TOKEN}\n+");
      } else {
        patch.append(' ');
      }
      patch.append(ANGULAR_LINES[number - 1]).append('\n');
    }
    for (var model : MODELS) {
      var unread =
          new PullRequest().patched(ANGULAR, patch.toString()).carried(quoted, earlierRound);
      unread.changes = (round, path) -> FileChange.CHANGED;
      assertOpen(unread.next(model), quoted);

      var read = new PullRequest().patched(ANGULAR, patch.toString()).carried(quoted, earlierRound);
      read.changes = (round, path) -> FileChange.CHANGED;
      read.headFiles = path -> Optional.of(List.of(ANGULAR_LINES));
      assertClosed(read, read.next(model), quoted, earlierRound);
    }
  }

  /**
   * The pull request replaces a written-out token with a build argument, and the carried finding,
   * on line 2, quotes the removed line: it was raised on the lines the pull request removes, so the
   * stand-ins now on its line are not what it reports, even on a file unchanged since. Held whether
   * that side is stored with the finding or only its quote, on removed lines alone, tells it.
   */
  @ParameterizedTest
  @CsvSource({"true, true", "true, false", "false, true", "false, false"})
  void aCarriedFindingRaisedOnRemovedLinesIsHeld(boolean stored, boolean earlierRound) {
    var written = "ENV API_TOKEN=" + fake.genericSecret(32);
    var patch =
        "@@ -1,4 +1,5 @@\n"
            + " FROM nginx:latest\n"
            + "+ARG API_TOKEN\n"
            + "-"
            + written
            + "\n"
            + "+ENV API_TOKEN=${API_TOKEN}\n"
            + " WORKDIR /srv\n"
            + " EXPOSE 80\n";
    var finding =
        new ReviewResponse.Finding(
            "high",
            "high",
            "Dockerfile",
            2,
            "Hardcoded API token was committed and is still exposed in the branch history",
            "The token was written out in the Dockerfile; the secret stays readable in history.",
            written,
            null);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().patched("Dockerfile", patch).carried(finding, earlierRound);
      pullRequest.changes = raisedOn(stored ? DiffLineResolver.Side.LEFT : null);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * The side stored with a carried finding says it was raised on removed lines, and it quotes
   * nothing: held on a file unchanged since, as the stored side is what tells.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingStoredAsRaisedOnRemovedLinesIsHeldWithoutAQuote(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(VET_BOARD_TOKEN, earlierRound);
      pullRequest.changes = raisedOn(DiffLineResolver.Side.LEFT);
      assertOpen(pullRequest.next(model), VET_BOARD_TOKEN);

      var right =
          new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(VET_BOARD_TOKEN, earlierRound);
      right.changes = raisedOn(DiffLineResolver.Side.RIGHT);
      assertClosed(right, right.next(model), VET_BOARD_TOKEN, earlierRound);
    }
  }

  /**
   * The cited-line rail on its own, asked whatever runs before it: a finding the stored side says
   * was raised on removed lines is not read on its line, and one raised on the right side of a file
   * unchanged since is.
   */
  @Test
  void theCitedLineRailAloneDoesNotReadAFindingRaisedOnRemovedLines() {
    for (var side : List.of(DiffLineResolver.Side.LEFT, DiffLineResolver.Side.RIGHT)) {
      var resolver =
          new DiffLineResolver(
              Map.of(ANGULAR, added(ANGULAR_LINES)),
              List.of(ANGULAR),
              DiffLineResolver.HeadFiles.NONE,
              raisedOn(side));

      assertEquals(
          side == DiffLineResolver.Side.RIGHT,
          StandInLines.of(VET_BOARD_TOKEN, resolver).citedAsRaised(VET_BOARD_TOKEN, 0, resolver),
          side.toString());
    }
  }

  /**
   * A carried finding on line 2 quoting a line the pull request removes far below it, which no line
   * of the new file holds: the quote stands on removed lines alone, so the finding is held.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingQuotingALineRemovedFarFromItIsHeld(boolean earlierRound) {
    var written = "ENV API_TOKEN=" + fake.genericSecret(32);
    var patch = new StringBuilder("@@ -1,26 +1,26 @@\n");
    patch.append(" FROM nginx:latest\n").append(" ARG API_TOKEN\n");
    patch.append(" ENV APP_API_TOKEN=${API_TOKEN}\n");
    for (int i = 4; i <= 22; i++) {
      patch.append(" RUN echo step").append(i).append('\n');
    }
    patch.append('-').append(written).append('\n').append("+ENV LOG_LEVEL=debug\n");
    patch.append(" WORKDIR /srv\n").append(" USER app\n").append(" EXPOSE 80\n");
    var finding =
        new ReviewResponse.Finding(
            "high",
            "high",
            "Dockerfile",
            3,
            "Hardcoded API token is baked into the image",
            "The ENV line writes the credential out.",
            written,
            null);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().patched("Dockerfile", patch.toString()).carried(finding, earlierRound);
      pullRequest.changes = raisedOn(null);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * The pull request removes one of two lines that copy {@code API_TOKEN}, and the carried finding,
   * on line 3, quotes the one the new file keeps: its quote stands on the new side as well as on
   * the removed line, so it was not raised on removed lines alone, and on a file unchanged since it
   * is closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingWhoseQuotedLineIsRemovedOnlyElsewhereIsClosed(boolean earlierRound) {
    var patch =
        "@@ -1,6 +1,5 @@\n"
            + " FROM nginx:latest\n"
            + " ARG API_TOKEN\n"
            + " ENV APP_API_TOKEN=${API_TOKEN}\n"
            + " WORKDIR /srv\n"
            + "-ENV APP_API_TOKEN=${API_TOKEN}\n"
            + " EXPOSE 80\n";
    var finding =
        withQuote(
            on("Dockerfile", 3, "API_TOKEN is baked into the image"),
            "ENV APP_API_TOKEN=${API_TOKEN}");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().patched("Dockerfile", patch).carried(finding, earlierRound);
      pullRequest.changes = raisedOn(null);

      assertClosed(pullRequest, pullRequest.next(model), finding, earlierRound);
    }
  }

  /**
   * A quote stands on removed lines only when a patch removes it and keeps it nowhere: on the lines
   * of a file the pull request deletes, and not for a file not named or a blank quote.
   */
  @Test
  void aQuoteOnTheLinesOfADeletedFileStandsOnRemovedLinesOnly() {
    var resolver =
        new DiffLineResolver(
            Map.of("Dockerfile", "@@ -1,2 +0,0 @@\n-FROM nginx:latest\n-ENV API_TOKEN=secret\n"));

    assertTrue(resolver.quotedOnRemovedLinesOnly("Dockerfile", "ENV API_TOKEN=secret"));
    assertFalse(resolver.quotedOnRemovedLinesOnly(null, "ENV API_TOKEN=secret"));
    assertFalse(resolver.quotedOnRemovedLinesOnly("Dockerfile", " "));
    assertFalse(resolver.quotedOnRemovedLinesOnly("Dockerfile", "ENV OTHER=value"));
  }

  /**
   * Round changes that call every file unchanged since the round that raised its findings, with
   * {@code side} stored as the side each finding was raised on ({@code null} for none stored).
   */
  private static DiffLineResolver.RoundChanges raisedOn(DiffLineResolver.Side side) {
    return new DiffLineResolver.RoundChanges() {
      @Override
      public FileChange since(int round, String path) {
        return FileChange.UNCHANGED;
      }

      @Override
      public Optional<DiffLineResolver.RaisedAnchor> raisedAnchor(String key) {
        return Optional.ofNullable(side).map(s -> new DiffLineResolver.RaisedAnchor(s, true));
      }
    };
  }

  // --- The rounds after a close ---

  /**
   * Round one raises the finding, round two closes it by its id, and round three neither closes,
   * counts nor names it again; once its file leaves the diff, round four does not supersede it.
   * {@link FollowUpRounds} checks {@link OpenSetInvariants} between every two rounds.
   */
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void theReportedRoundsCloseIsMadeOnce(BlockingStrictness mode) {
    for (var reports : List.of(true, false)) {
      var rounds = new FollowUpRounds(mode);
      rounds.modelReports = reports;
      rounds.patches.put(ANGULAR, added(ANGULAR_LINES));
      rounds.round(List.of(VET_BOARD_TOKEN));

      var closing = rounds.round(List.of());

      assertEquals(1, closing.resolvedPreviousCount(), mode + " " + reports);
      assertEquals(
          List.of(new ReviewResult.PreviousFindingStatus(1, "resolved", NOTE)),
          closing.previousStatuses());
      assertTrue(rounds.open().isEmpty());

      // A finding a newer round closed is not shown to the model again (#470).
      rounds.answer =
          statuses -> statuses.stream().filter(s -> !key(VET_BOARD_TOKEN).equals(s.key())).toList();
      assertClosesNothing(rounds.round(List.of()));
      rounds.pushWithout(ANGULAR);
      assertClosesNothing(rounds.round(List.of()));
    }
  }

  /**
   * Round one raises the finding while the diff shows none of its lines, round two another finding,
   * so the first is an older round's from then on; round three, which shows its lines, closes it
   * through the backstop, and the rounds after neither close, count, name nor supersede it.
   */
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void anOlderRoundsCloseIsMadeOnce(BlockingStrictness mode) {
    for (var reports : List.of(true, false)) {
      var rounds = new FollowUpRounds(mode);
      rounds.modelReports = reports;
      rounds.round(List.of(VET_BOARD_TOKEN));
      rounds.round(List.of(OTHER));
      rounds.patches.put(ANGULAR, added(ANGULAR_LINES));

      var closing = rounds.round(List.of());

      assertEquals(1, closing.resolvedPreviousCount(), mode + " " + reports);
      assertEquals(List.of(VET_BOARD_TOKEN), closing.earlierRoundClosedMembers());
      assertEquals(
          NOTE,
          closing.earlierRoundClosingStatuses("resolved").get(0).note(),
          mode + " " + reports);
      assertEquals(List.of(OTHER.title()), rounds.open().stream().map(Finding::title).toList());

      assertClosesNothing(rounds.round(List.of()));
      rounds.pushWithout(ANGULAR);
      assertClosesNothing(rounds.round(List.of()));
      assertEquals(List.of(OTHER.title()), rounds.open().stream().map(Finding::title).toList());
    }
  }

  private static void assertClosesNothing(ReviewResult result) {
    assertEquals(0, result.resolvedPreviousCount(), result.previousStatuses().toString());
    assertEquals(0, result.supersededPreviousCount(), result.previousStatuses().toString());
    assertFalse(result.hasSupersededPrevious());
    assertTrue(result.earlierRoundClosedMembers().isEmpty());
    assertTrue(
        result.previousStatuses().stream().noneMatch(s -> NOTE.equals(s.note())),
        result.previousStatuses().toString());
  }
}
