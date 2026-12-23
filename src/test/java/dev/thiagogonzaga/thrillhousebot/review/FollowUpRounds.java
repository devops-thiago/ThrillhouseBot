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
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.FileChange;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import tools.jackson.databind.ObjectMapper;

/**
 * A pull request reviewed round after round, each round fed what the round before it left: the
 * stored response, and a thread for every finding the round kept that is rated for one and that
 * GitHub accepts. A round runs the status screen, both duplicate guards and the verdict, as the
 * pipeline does, on a head that never moves, so every finding stays present. {@link
 * OpenSetInvariants} is checked between every two rounds.
 */
final class FollowUpRounds {

  static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));

  private static final ObjectMapper MAPPER = TestMappers.strict();
  private static final GitHubReviewClient.ReviewResponse.User BOT_USER =
      new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]");
  private static final GitHubReviewClient.ReviewResponse.User MAINTAINER =
      new GitHubReviewClient.ReviewResponse.User("maintainer");
  private static final CiStatusEvaluator.CiEvaluation CI_CLEAR =
      new CiStatusEvaluator.CiEvaluation(List.of(), false);
  private static final DiffBudgetPlanner.BudgetPlan PLAN =
      DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();

  private final VerdictBuilder verdicts;
  private final FollowUpAnalyzer analyzer = new FollowUpAnalyzer(MAPPER);
  private final List<ReviewResponse> stored = new ArrayList<>();
  private final List<GitHubReviewClient.PullRequestComment> comments = new ArrayList<>();
  private final List<GitHubCommentClient.IssueComment> conversation = new ArrayList<>();
  private final List<ReviewResult> results = new ArrayList<>();
  private long nextId = 1000;

  /** Whether GitHub opens the thread the round posts for a finding; every one by default. */
  Predicate<ReviewResponse.Finding> gitHubAccepts = finding -> true;

  /** The finding rows the rounds write; a test can lose a round's write. */
  final InMemoryFindingStates states = new InMemoryFindingStates(BOT);

  /** The closed findings whose thread GitHub leaves open this round, by key. */
  Set<String> unresolvedThreads = Set.of();

  /** The threads the newest round was handed from earlier closes. */
  List<AddressedThreads.Left> lastThreads = List.of();

  /** Whether the newest round had anything to tell the pull request. */
  boolean lastMoved;

  /** Whether the rounds end without their response stored, as when the process stops there. */
  boolean losesResponses;

  /** The head of each stored round; {@code null} for one stored as given. */
  private final List<String> heads = new ArrayList<>();

  /** Whether the model reports the listed findings as unresolved, or says nothing about them. */
  boolean modelReports = true;

  /** For each pushed file, how many rounds were stored when it was pushed. */
  private final Map<String, Integer> pushedAfter = new HashMap<>();

  /** The blocking mode {@link #verdicts} builds under, which the open set is listed under. */
  private final BlockingStrictness mode;

  private final OpenSetInvariants.ClosedEntries closedEntries;

  /** The files a push took out of the diff. */
  private final Set<String> left = new HashSet<>();

  /**
   * The patch of each file whose lines the diff shows, by path; a file with none shows no line. A
   * file a push took out of the diff shows nothing, whatever this holds.
   */
  final Map<String, String> patches = new HashMap<>();

  /** What the model answers in place of the statuses built for it. */
  UnaryOperator<List<ReviewResponse.PreviousFindingStatus>> answer = statuses -> statuses;

  /**
   * The PR text the review read, which the listing, the status screen and the verdict read; none by
   * default.
   */
  String prText;

  FollowUpRounds(BlockingStrictness mode) {
    this(
        new VerdictBuilder(new PrSummaryGenerator(false), new FollowUpAnalyzer(MAPPER), BOT, mode),
        mode);
  }

  /**
   * @param mode the blocking mode {@code verdicts} builds under
   */
  FollowUpRounds(VerdictBuilder verdicts, BlockingStrictness mode) {
    this.verdicts = verdicts;
    this.mode = mode;
    this.closedEntries = new OpenSetInvariants.ClosedEntries(mode);
  }

  static ReviewResponse.Finding finding(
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

  static String key(ReviewResponse.Finding finding) {
    return SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title());
  }

  /** A round already stored, with a thread for each of its findings rated for one. */
  void alreadyStored(List<ReviewResponse.Finding> findings) {
    alreadyStored(ReviewResponse.builder().findings(findings).build());
  }

  /** A round stored as given, as an earlier release wrote it. */
  void alreadyStored(ReviewResponse round) {
    stored.add(round);
    heads.add(null);
    post(round.findings());
  }

  /** Discussion replies on the bot's threads until the pull request carries {@code total}. */
  void padCommentsTo(int total, String body) {
    var roots = List.copyOf(comments);
    for (var i = 0; comments.size() < total; i++) {
      var root = roots.get(i % roots.size());
      comments.add(
          GitHubReviewClient.PullRequestComment.builder(nextId++)
              .inReplyToId(root.id())
              .path(root.path())
              .body(body)
              .user(new GitHubReviewClient.ReviewResponse.User("contributor"))
              .authorAssociation("NONE")
              .build());
    }
  }

  /** The context a round over the stored rounds is built from. */
  ReviewContextLoader.ReviewContext context(List<ReviewResponse.Finding> raised) {
    var storedRounds = new ArrayList<>(stored).reversed();
    var jsons = storedRounds.stream().map(round -> MAPPER.valueToTree(round).toString()).toList();
    var storedHeads = new ArrayList<>(heads).reversed();
    var unrecorded = UnrecordedFindings.of(states.rows.values(), storedRounds, storedHeads);
    var priorRounds = UnrecordedFindings.joined(storedRounds, unrecorded.rounds());
    var paths = new TreeSet<String>();
    priorRounds.forEach(
        round ->
            Stream.concat(round.findings().stream(), round.unrecordedFindings().stream())
                .forEach(f -> paths.add(f.file())));
    raised.forEach(f -> paths.add(f.file()));
    paths.removeAll(left);
    var shown = new HashMap<String, String>();
    patches.forEach(
        (path, patch) -> {
          if (paths.contains(path)) {
            shown.put(path, patch);
          }
        });
    var files = new ArrayList<FileDiff>();
    paths.forEach(
        path ->
            files.add(
                FileDiff.builder(path)
                    .status("added")
                    .additions(1)
                    .changes(1)
                    .patch(shown.get(path))
                    .build()));
    var rounds = stored.size();
    DiffLineResolver.RoundChanges unchanged =
        (round, path) ->
            // A round with no stored response stands after the stored ones: any push came after it.
            Math.max(rounds - 1 - round, 0) < pushedAfter.getOrDefault(path, 0)
                ? FileChange.CHANGED
                : FileChange.UNCHANGED;
    return ReviewContextLoader.ReviewContext.builder(
            files,
            () -> new DiffLineResolver(shown, paths, DiffLineResolver.HeadFiles.NONE, unchanged))
        .priorAiResponseJsons(jsons)
        .priorAiResponses(priorRounds)
        .firstVisibleReview(priorRounds.isEmpty())
        .priorRoundHeads(UnrecordedFindings.joined(storedHeads, unrecorded.heads()))
        .hasContext(!priorRounds.isEmpty())
        .previousAiResponseJson(jsons.isEmpty() ? null : jsons.get(0))
        .inlineComments(List.copyOf(comments))
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .conversationComments(List.copyOf(conversation))
        .build()
        .withVerifiedWriters(KnownWriters.ALL);
  }

  /** What the guards leave of {@code raised} in a round over the stored rounds. */
  ReviewResponse guarded(
      ReviewContextLoader.ReviewContext ctx, List<ReviewResponse.Finding> raised) {
    if (!ctx.hasContext()) {
      return ReviewResponse.builder().findings(raised).build();
    }
    var lineResolver = ctx.lineResolver();
    var listing = FollowUpAnalyzer.priorListing(ctx, () -> lineResolver, BOT, prText);
    var statuses = new ArrayList<ReviewResponse.PreviousFindingStatus>();
    var settled = FollowUpAnalyzer.settledPreviousIds(ctx.priorAiResponses());
    for (var i = 0; modelReports && i < listing.findings().size(); i++) {
      if (settled.contains(i + 1)) {
        // The prompt does not show it, so the model has no key to report it under.
        continue;
      }
      statuses.add(
          new ReviewResponse.PreviousFindingStatus(
              i + 1, "unresolved", "still there", key(listing.findings().get(i))));
    }
    var screened =
        FollowUpAnalyzer.screenModelStatuses(
            ReviewResponse.builder()
                .findings(raised)
                .previousFindingsStatus(answer.apply(statuses))
                .build(),
            ctx,
            lineResolver,
            BOT,
            prText);
    var unanswered =
        analyzer.dropRepliedDuplicates(
            screened,
            ctx.priorAiResponseJsons(),
            ctx.inlineComments(),
            BOT,
            KnownWriters.ALL,
            lineResolver);
    var uncleared =
        FollowUpAnalyzer.withoutConversationCleared(
            unanswered,
            ctx.priorAiResponses(),
            roundStarts(),
            ctx.conversationComments(),
            lineResolver,
            BOT,
            KnownWriters.ALL);
    return FollowUpAnalyzer.withoutOpenThreadDuplicates(
        uncleared,
        ctx.priorAiResponses(),
        ctx.inlineComments(),
        lineResolver,
        VerdictBuilder.renameTargets(ctx.files()),
        BOT);
  }

  /** When each stored round started, newest first: one a day. */
  private List<Instant> roundStarts() {
    var starts = new ArrayList<Instant>();
    for (var round = stored.size() - 1; round >= 0; round--) {
      starts.add(FIRST_ROUND.plus(round, ChronoUnit.DAYS));
    }
    return starts;
  }

  private static final Instant FIRST_ROUND = Instant.parse("2026-01-01T00:00:00Z");

  /** Runs one round raising {@code raised}, posts its threads and stores it. */
  ReviewResult round(List<ReviewResponse.Finding> raised) {
    var ctx = context(raised);
    var guarded = guarded(ctx, raised);
    var result = build(ctx, guarded);
    var at = "round " + (results.size() + 1);
    if (!results.isEmpty()) {
      OpenSetInvariants.assertRoundFollows(
          results.getLast(), result, ctx.previousFindingsList(), mode, at);
    }
    // A close whose response is lost binds no later round: none of them can know of it.
    closedEntries.check(
        results.isEmpty() || losesResponses ? null : results.getLast(),
        result,
        ctx.previousFindingsList(),
        guarded.findings(),
        at);
    recordRows(ctx, result, at);
    post(guarded.findings());
    if (!losesResponses) {
      stored.add(result.recordedResponse(guarded));
      heads.add(at);
    }
    results.add(result);
    return result;
  }

  /**
   * Writes the round's finding rows as the orchestrator does, and checks that the rows left open
   * are exactly the findings the round lists as open. A write the test loses is checked by the
   * round after it.
   */
  private void recordRows(ReviewContextLoader.ReviewContext ctx, ReviewResult result, String at) {
    var prepared = states.prepare(request(at), ctx, result);
    lastThreads = prepared.update().threads();
    lastMoved = prepared.moved(result);
    var pending = prepared.afterThreads(unresolvedThreads);
    if (states.losesWrites) {
      assertThrows(IllegalStateException.class, () -> states.save(pending));
      return;
    }
    states.save(pending);
    assertEquals(
        OpenSetInvariants.openSet(result, mode).keySet(), states.openKeys(), at + ": open rows");
  }

  private static ReviewOrchestrator.ReviewRequest request(String head) {
    return ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 1)
        .commitSha(head)
        .prTitle("t")
        .prDescription("")
        .baseSha("base")
        .defaultBranch("main")
        .installationId(1L)
        .repositoryId(TestScopes.REPOSITORY_ID)
        .build();
  }

  /** The verdict of a round, without posting or storing anything, given {@link #prText}. */
  ReviewResult build(ReviewContextLoader.ReviewContext ctx, ReviewResponse guarded) {
    return verdicts.build(
        ctx,
        guarded,
        CI_CLEAR,
        PLAN,
        new VerdictBuilder.RoundSources(
            "",
            CiFailureCitations.NONE,
            new VerdictBuilder.LinkedIssueContext("", BaseCodeCitations.NONE),
            VerdictBuilder.CheckedInputs.EMPTY,
            null,
            null,
            prText));
  }

  private void post(List<ReviewResponse.Finding> kept) {
    for (var i = 0; i < kept.size(); i++) {
      var finding = kept.get(i);
      if (Finding.fromAiResponse(finding).postsInline() && gitHubAccepts.test(finding)) {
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
    }
  }

  /** A push that takes {@code path} out of the pull request's diff. */
  void pushWithout(String path) {
    push(path);
    left.add(path);
  }

  /** A push that changes {@code path}: it reads as changed since every round stored so far. */
  void push(String path) {
    pushedAfter.put(path, stored.size());
  }

  /** A maintainer's reply on the thread of {@code finding}. */
  void reply(ReviewResponse.Finding finding, String body) {
    var root =
        comments.stream()
            .filter(c -> c.inReplyToId() == null && c.body().contains("key=" + key(finding)))
            .findFirst()
            .orElseThrow();
    comments.add(
        GitHubReviewClient.PullRequestComment.builder(nextId++)
            .inReplyToId(root.id())
            .path(finding.file())
            .body(body)
            .user(MAINTAINER)
            .authorAssociation("OWNER")
            .build());
  }

  /** A maintainer's comment on the pull request conversation. */
  void say(String body) {
    // Written after the newest stored round started, as a comment on its review is.
    conversation.add(
        IssueComments.of(
            nextId++,
            body,
            MAINTAINER,
            "OWNER",
            FIRST_ROUND
                .plus(stored.size(), ChronoUnit.DAYS)
                .minus(1, ChronoUnit.HOURS)
                .toString()));
  }

  /** How many threads the bot has opened on {@code file}. */
  long threadsOn(String file) {
    return comments.stream()
        .filter(c -> c.inReplyToId() == null && c.user() == BOT_USER && file.equals(c.path()))
        .count();
  }

  /** The findings the newest round lists as open. */
  List<Finding> open() {
    return PrSummaryGenerator.currentState(results.getLast(), mode).result().findings();
  }
}
