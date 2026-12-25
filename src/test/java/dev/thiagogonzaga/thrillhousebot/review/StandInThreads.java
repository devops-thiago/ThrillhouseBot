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
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.FileChange;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import tools.jackson.databind.ObjectMapper;

/**
 * Fixtures for the #1631 tests: an open finding carried from an earlier round is held to the
 * stand-in rule a new model secret finding is held to ({@link SecurityScan#reportsStandInSecret}).
 * One that reports a secret on lines that assign only an interpolation or a placeholder is closed
 * as {@code resolved} under the rule's note, its thread resolved and the close counted and named
 * once: the effective previous round's finding by its id ({@link
 * FollowUpAnalyzer#closeStandInSecrets}), an older round's by the backstop. A finding a maintainer
 * answered, cleared or declined keeps the state that gives it.
 *
 * <p>The files are the ones ThrillhouseBot-test's pull requests add, as their patches show them.
 */
final class StandInThreads {

  private StandInThreads() {}

  static final ObjectMapper MAPPER = TestMappers.strict();

  static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));

  static final GitHubReviewClient.ReviewResponse.User BOT_USER =
      new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]");

  static final GitHubReviewClient.ReviewResponse.User MAINTAINER =
      new GitHubReviewClient.ReviewResponse.User("maintainer");

  static final CiStatusEvaluator.CiEvaluation CI_CLEAR =
      new CiStatusEvaluator.CiEvaluation(List.of(), false);

  static final DiffBudgetPlanner.BudgetPlan PLAN =
      DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();

  static final String NOTE = SecurityScan.STAND_IN_NOTE;

  static final String ANGULAR = "angular/Dockerfile";

  /** ThrillhouseBot-test#301's {@code angular/Dockerfile}. */
  static final String[] ANGULAR_LINES = {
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

  static final String RUST = "rust/Dockerfile";

  /** ThrillhouseBot-test#296's {@code rust/Dockerfile}. */
  static final String[] RUST_LINES = {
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

  static final String KOTLIN_CI = ".github/workflows/kotlin-ci.yml";

  /** ThrillhouseBot-test#294's {@code kotlin-ci.yml}: a job-level {@code env:} block. */
  static final String[] KOTLIN_CI_LINES = {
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

  static final String REACT_CI = ".github/workflows/react-ci.yml";

  /** ThrillhouseBot-test#300's {@code react-ci.yml}: a step-level {@code env:} block. */
  static final String[] REACT_CI_LINES = {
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

  static final String NODE_CI = ".github/workflows/node-ci.yml";

  /** ThrillhouseBot-test#299's {@code node-ci.yml}. */
  static final String[] NODE_CI_LINES = {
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
  static final ReviewResponse.Finding VET_BOARD_TOKEN =
      ReviewResponse.Finding.builder()
          .risk("high")
          .confidence("medium")
          .file(ANGULAR)
          .line(10)
          .title("API_TOKEN is baked into the image as an ENV value nothing reads")
          .description(
              "Line 9 declares `ARG API_TOKEN` and line 10 declares `ENV"
                  + " VET_BOARD_API_TOKEN=${API_TOKEN}`, which persists whatever secret is passed as a"
                  + " build argument into the final image's metadata. The bearer header is built from"
                  + " the hardcoded constant, so the credential must be treated as exposed.")
          .build();

  /** ThrillhouseBot-test#296 thread 4336553860, on the bare {@code ARG RAIL_API_TOKEN}. */
  static final ReviewResponse.Finding RAIL_TOKEN =
      ReviewResponse.Finding.builder()
          .risk("medium")
          .confidence("medium")
          .file(RUST)
          .line(8)
          .title("API token passed as build ARG is persisted in image metadata")
          .description(
              "Lines 8-9 are `ARG RAIL_API_TOKEN` and `ENV RAIL_API_TOKEN=${RAIL_API_TOKEN}`. A value"
                  + " supplied with --build-arg is recorded in the image's build metadata.")
          .build();

  /** ThrillhouseBot-test#294 thread 4584756533, on the job's {@code env:} line. */
  static final ReviewResponse.Finding REGISTRY_SECRET =
      ReviewResponse.Finding.builder()
          .risk("low")
          .confidence("high")
          .file(KOTLIN_CI)
          .line(12)
          .title("REGISTRY_TOKEN secret exported to every step but consumed by none")
          .description(
              "The test job sets the secret at job level, which places it in the environment of every"
                  + " step in the job.")
          .build();

  /** ThrillhouseBot-test#300 thread 4575065837, on the step's {@code env:} line. */
  static final ReviewResponse.Finding REPORT_SECRET =
      ReviewResponse.Finding.builder()
          .risk("low")
          .confidence("high")
          .file(REACT_CI)
          .line(22)
          .title("CI step injects secrets.API_TOKEN into an environment nothing consumes")
          .description(
              "The step's only command is `cp dist/report.html report.html`, which reads no"
                  + " environment variable.")
          .build();

  /**
   * ThrillhouseBot-test#299 thread 4584757211: GitHub Actions does not expand {@code ${VAR}} in an
   * {@code env:} mapping. A correctness claim on a stand-in line, not a secret exposure.
   */
  static final ReviewResponse.Finding UNEXPANDED =
      ReviewResponse.Finding.builder()
          .risk("low")
          .confidence("medium")
          .file(NODE_CI)
          .line(21)
          .title(
              "Workflow env value uses shell-style expansion that GitHub Actions env mappings do not"
                  + " perform")
          .description(
              "The test step passes the token as `REVIEW_API_TOKEN: ${REVIEW_API_TOKEN}`. GitHub does"
                  + " not run shell substitution on env block values, so the step receives the literal"
                  + " characters, not the secret: the credential is never forwarded.")
          .suggestionNew("          REVIEW_API_TOKEN: ${{ secrets.REVIEW_API_TOKEN }}")
          .build();

  /** A finding on another file, raised in the round after, so the ones before it are older. */
  static final ReviewResponse.Finding OTHER =
      ReviewResponse.Finding.builder()
          .risk("low")
          .confidence("high")
          .file("docs/CONFIG.md")
          .line(4)
          .title("The quick start runs a script this change removes")
          .description("Step 2 runs ./build.sh, which the change deletes.")
          .build();

  /** The model reports every finding it is shown as unresolved. */
  static final UnaryOperator<List<ReviewResponse.PreviousFindingStatus>> REPORTS =
      statuses -> statuses;

  /** The model says nothing about any finding it is shown. */
  static final UnaryOperator<List<ReviewResponse.PreviousFindingStatus>> SILENT =
      statuses -> List.of();

  static final List<UnaryOperator<List<ReviewResponse.PreviousFindingStatus>>> MODELS =
      List.of(REPORTS, SILENT);

  /** A patch that adds a file of {@code lines}. */
  static String added(String... lines) {
    var sb = new StringBuilder("@@ -0,0 +1," + lines.length + " @@\n");
    for (var line : lines) {
      sb.append('+').append(line).append('\n');
    }
    return sb.toString();
  }

  /** {@code lines} with the line at {@code number} (1-based) replaced by {@code text}. */
  static String[] withLine(String[] lines, int number, String text) {
    var changed = lines.clone();
    changed[number - 1] = text;
    return changed;
  }

  static ReviewResponse.Finding withQuote(ReviewResponse.Finding finding, String quote) {
    return ReviewResponse.Finding.builder()
        .risk(finding.risk())
        .confidence(finding.confidence())
        .file(finding.file())
        .line(finding.line())
        .title(finding.title())
        .description(finding.description())
        .suggestionOld(quote)
        .suggestionNew(finding.suggestionNew())
        .build();
  }

  static String key(ReviewResponse.Finding finding) {
    return SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title());
  }

  /**
   * A pull request: the rounds stored so far, oldest first, each finding on a thread of its own,
   * the conversation and what the diff shows.
   */
  static final class PullRequest {
    final List<ReviewResponse> stored = new ArrayList<>();
    final Map<String, String> patches = new LinkedHashMap<>();
    final List<GitHubReviewClient.PullRequestComment> comments = new ArrayList<>();
    final List<GitHubCommentClient.IssueComment> conversation = new ArrayList<>();
    DiffLineResolver.RoundChanges changes = (round, path) -> FileChange.UNCHANGED;
    SecurityScan scan = SecurityScan.disabled();
    String reviewedDiff = "";
    VerifiedWriters writers = KnownWriters.ALL;

    /** The files at the head commit: none can be read by default. */
    DiffLineResolver.HeadFiles headFiles = DiffLineResolver.HeadFiles.NONE;

    /** How the round reads the inline comments on the pull request: all of them by default. */
    UnaryOperator<InlineComments> inlineRead = read -> read;

    long nextId = 500;

    /** Whether the reviews on the pull request can be listed. */
    boolean reviewsRead = true;

    /** When every stored round started: before the conversation unless a test says otherwise. */
    Instant roundsStarted = Instant.EPOCH;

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
      stored.add(ReviewResponse.builder().findings(List.of(findings)).build());
      for (var i = 0; i < findings.length; i++) {
        var finding = findings[i];
        comments.add(
            GitHubReviewClient.PullRequestComment.builder(nextId++)
                .path(finding.file())
                .body(
                    "**"
                        + finding.title()
                        + "**\n\n"
                        + finding.description()
                        + "\n\n"
                        + SuggestionFormatter.findingMarker(
                            i + 1, finding.file(), finding.line(), finding.title()))
                .user(BOT_USER)
                .build());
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
          GitHubReviewClient.PullRequestComment.builder(nextId++)
              .inReplyToId(root(finding))
              .path(finding.file())
              .body(body)
              .user(author)
              .authorAssociation(association)
              .build());
      return this;
    }

    PullRequest say(String body) {
      conversation.add(
          IssueComments.of(nextId++, body, MAINTAINER, "OWNER", "2026-12-01T00:00:00Z"));
      return this;
    }

    private static GitHubReviewClient.ReviewResponse review(String time) {
      return GitHubReviewClient.ReviewResponse.builder(1)
          .user(BOT_USER)
          .state("COMMENTED")
          .body("Findings below.")
          .submittedAt(time)
          .build();
    }

    ReviewContextLoader.ReviewContext context() {
      // The threads appeared a second after the rounds started, with their review.
      var shown = roundsStarted.plusSeconds(1).toString();
      var inReview =
          comments.stream()
              .map(c -> c.toBuilder().createdAt(shown).pullRequestReviewId(1L).build())
              .toList();
      var priorRounds = new ArrayList<>(stored).reversed();
      var jsons = priorRounds.stream().map(round -> MAPPER.valueToTree(round).toString()).toList();
      var paths = new TreeSet<>(patches.keySet());
      stored.forEach(round -> round.findings().forEach(f -> paths.add(f.file())));
      var files =
          paths.stream()
              .map(
                  path ->
                      FileDiff.builder(path)
                          .status("added")
                          .additions(1)
                          .changes(1)
                          .patch(patches.get(path))
                          .build())
              .toList();
      var resolver = new DiffLineResolver(patches, paths, headFiles, changes);
      var ctx =
          ReviewContextLoader.ReviewContext.builder(files, () -> resolver)
              .diff(reviewedDiff)
              .priorAiResponseJsons(jsons)
              .priorAiResponses(priorRounds)
              .firstVisibleReview(false)
              .hasContext(true)
              .previousAiResponseJson(jsons.get(0))
              .priorRoundStarts(Collections.nCopies(stored.size(), roundsStarted))
              .priorReviews(reviewsRead ? List.of(review(shown)) : List.of())
              .priorReviewsRead(reviewsRead)
              .inlineComments(inReview)
              .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
              .conversationComments(List.copyOf(conversation))
              .build()
              .withVerifiedWriters(writers);
      return ReviewContexts.withInlineCommentsRead(
          ctx, inlineRead.apply(new InlineComments(inReview, true)));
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
              ctx,
              ReviewResponse.builder().previousFindingsStatus(model.apply(shown)).build(),
              CI_CLEAR,
              PLAN);
      return new Replayed(result, previous, List.copyOf(comments));
    }
  }

  /** A replayed round and the findings its status ids are positions in. */
  record Replayed(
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

    ReviewResponse.Finding findingOf(ReviewResult.PreviousFindingStatus status) {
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
  static void assertClosed(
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
  static void assertOpen(Replayed replayed, ReviewResponse.Finding finding) {
    var status = replayed.statusOf(finding);
    assertEquals("unresolved", status.status(), status.toString());
    assertTrue(replayed.lists(finding));
    assertEquals(0, replayed.result().resolvedPreviousCount());
  }

  /**
   * A patch of ThrillhouseBot-test#301's file that shows lines 9 to 11: {@code ARG API_TOKEN}, the
   * {@code ENV} line that copies it, and the line below.
   */
  static final String ANGULAR_GAP_PATCH =
      """
      @@ -9,3 +9,3 @@
       ARG API_TOKEN
      -ENV VET_BOARD_TOKEN=${API_TOKEN}
      +ENV VET_BOARD_API_TOKEN=${API_TOKEN}
       COPY --from=nginx:1.27-alpine /etc/nginx/mime.types /etc/nginx/mime.types
      """;

  static void assertHeld(String patch, ReviewResponse.Finding finding, boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest = new PullRequest().patched(ANGULAR, patch).carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  static final String DEPLOY_WORKFLOW = ".github/workflows/deploy.yml";

  static final String DEPLOY_TITLE = "DEPLOY_API_TOKEN secret is exported to every step";

  /**
   * A workflow whose one job's {@code env:} key, on line 6, sets {@code DEPLOY_API_TOKEN} to {@code
   * value} on line 7.
   */
  static String[] deployWorkflow(String value) {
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
   * The first seven lines of {@code path}: a properties file that copies {@code API_TOKEN} into a
   * credential-named key on line 3, or a shell script that does on line 4, inside a function, each
   * below a line that declares {@code API_TOKEN} from a stand-in.
   */
  static List<String> orderFreeLines(String path) {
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
  static String orderFreePatch(String path, int copyLine) {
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

  static final String NPM_IMAGE = "node/Dockerfile";

  static final String DOCKERFILE_PATH = "app/Dockerfile";

  static final String SPLIT_WORKFLOW = ".github/workflows/release.yml";

  static final String SPLIT_TITLE = "X_TOKEN secret is exported to every step";

  /**
   * The first 19 lines of the release workflow, whose deploy job's {@code env:} key, on line 12,
   * sets {@code X_TOKEN} to {@code copy} on line 13, followed by {@code rest}.
   */
  static List<String> splitWorkflowFile(String copy, String... rest) {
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
  static String splitWorkflowPatch(String copy) {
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

  static final String DEPLOY_SCRIPT = "scripts/deploy.sh";

  static final String EXPORTED_TITLE = "API_TOKEN secret is exported to every child process";

  /**
   * A high finding on {@code path:line} under {@code title}, with a description of two secret
   * words.
   */
  static ReviewResponse.Finding on(String path, int line, String title) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("medium")
        .file(path)
        .line(line)
        .title(title)
        .description("The secret token reaches every process the step starts.")
        .build();
  }

  /** A workflow {@code event} starts, whose job's {@code env:} maps a secret on line 8. */
  static String[] ciWorkflow(String event) {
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

  /** Filler lines that take a Dockerfile past {@link StandInFile#JUDGED_CHARACTERS}. */
  static final int OVER_BUDGET_FILLER = 1400;

  /** Filler lines that keep a Dockerfile within {@link StandInFile#JUDGED_CHARACTERS}. */
  static final int UNDER_BUDGET_FILLER = 1000;

  /**
   * A Dockerfile that declares {@code ARG API_TOKEN} on line 2, then holds {@code filler} lines of
   * about a hundred characters, and ends on {@code last}.
   */
  static String[] budgetDockerfile(int filler, String last) {
    var lines = new ArrayList<String>(List.of("FROM alpine:3.20", "ARG API_TOKEN"));
    for (int i = 0; i < filler; i++) {
      lines.add("RUN echo " + "f".repeat(90) + i);
    }
    lines.add(last);
    return lines.toArray(String[]::new);
  }

  /**
   * Round changes that call every file unchanged since the round that raised its findings, with
   * {@code side} stored as the side each finding was raised on ({@code null} for none stored).
   */
  static DiffLineResolver.RoundChanges raisedOn(DiffLineResolver.Side side) {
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

  static void assertClosesNothing(ReviewResult result) {
    assertEquals(0, result.resolvedPreviousCount(), result.previousStatuses().toString());
    assertEquals(0, result.supersededPreviousCount(), result.previousStatuses().toString());
    assertFalse(result.hasSupersededPrevious());
    assertTrue(result.earlierRoundClosedMembers().isEmpty());
    assertTrue(
        result.previousStatuses().stream().noneMatch(s -> NOTE.equals(s.note())),
        result.previousStatuses().toString());
  }
}
