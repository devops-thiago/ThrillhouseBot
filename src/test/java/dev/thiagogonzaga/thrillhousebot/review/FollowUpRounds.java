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
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import tools.jackson.databind.ObjectMapper;

/**
 * A pull request reviewed round after round, each round fed what the round before it left: the
 * stored response, and a thread for every finding the round kept that is rated for one and that
 * GitHub accepts. A round runs the status screen, both duplicate guards and the verdict, as the
 * pipeline does, on a head that moves only when a test pushes, so a finding stays present until
 * then. {@link OpenSetInvariants} is checked between every two rounds.
 */
final class FollowUpRounds {

  static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));

  private static final ObjectMapper MAPPER = TestMappers.strict();

  /** The stand-in rule runs with the scan off, in the guard as in the verdict. */
  private static final SecurityScan SCAN = SecurityScan.disabled();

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
  private final List<GitHubReviewClient.ReviewResponse> reviews = new ArrayList<>();
  private final List<ReviewResult> results = new ArrayList<>();
  private long nextId = 1000;

  /** Whether GitHub opens the thread the round posts for a finding; every one by default. */
  Predicate<ReviewResponse.Finding> gitHubAccepts = finding -> true;

  /** The finding rows the rounds write; a test can lose a round's write. */
  final InMemoryFindingStates states = new InMemoryFindingStates(BOT);

  /** The closed findings whose thread GitHub leaves open this round, by key. */
  Set<String> unresolvedThreads = Set.of();

  /** The review threads of the pull request, which each round resolves as the publisher does. */
  final InMemoryReviewThreads threads = new InMemoryReviewThreads(comments);

  private final AddressedThreads addressed = new AddressedThreads(threads, analyzer, BOT);

  /** The threads the newest round was handed from earlier closes. */
  List<AddressedThreads.Left> lastThreads = List.of();

  /** The root comments of the threads the newest round was handed for {@code finding}. */
  Set<Long> handedOn(ReviewResponse.Finding finding) {
    return lastThreads.stream()
        .filter(closeLeft -> key(finding).equals(closeLeft.key()))
        .flatMap(closeLeft -> closeLeft.rootIds().stream())
        .collect(Collectors.toSet());
  }

  /** The findings with no file the newest round holds its approval for, by key. */
  private Set<String> unplaced = Set.of();

  /** Whether the newest round had anything to tell the pull request. */
  boolean lastMoved;

  /** Whether the rounds end without their response stored, as when the process stops there. */
  boolean losesResponses;

  /**
   * Whether a round is stored with a response no later one can read, where it would be stored
   * otherwise.
   */
  boolean storesUnreadable;

  /** Whether the rounds can list the reviews on the pull request when they load. */
  boolean readsReviews = true;

  /** Whether newer reviews have pushed the bot's out of a listing that reached its limit. */
  boolean cutsReviews;

  /** Whether the time of the newest review cannot be read. */
  boolean losesReviewTime;

  /** Whether GitHub refuses the review a round posts, so the bot posts it as a comment. */
  boolean refusesReview;

  /** Whether a round posts each thread on its own, and a review only for what gets none. */
  boolean postsOneByOne;

  /** Whether the first round posts a summary before its review, which later rounds edit. */
  boolean postsSummary;

  /** As many reviews as a listing holds, none of them the bot's. */
  private static final List<GitHubReviewClient.ReviewResponse> NEWER_REVIEWS =
      LongStream.range(0, ReviewListing.MAX_LISTED_REVIEWS)
          .mapToObj(
              i ->
                  GitHubReviewClient.ReviewResponse.builder(1_000_000 + i)
                      .user(MAINTAINER)
                      .state("COMMENTED")
                      .body("x")
                      .submittedAt("2027-01-01T00:00:00Z")
                      .build())
          .toList();

  /** Whether the rounds read every inline comment, or stop at the limit of a read. */
  boolean readsAllComments = true;

  /** The head of each stored round. */
  private final List<String> heads = new ArrayList<>();

  /** The review session of each stored round: ids only ever grow, and a lost round uses one up. */
  private final List<Long> ids = new ArrayList<>();

  /** When each stored round started. */
  private final List<Instant> starts = new ArrayList<>();

  /** Whether the stored rounds say when they ended. */
  boolean knowsEnds = true;

  /** When each round started, stored or not, by its review session. */
  private final Map<Long, Instant> started = new HashMap<>();

  /** The rounds so far, stored or not: one a day. */
  private int days;

  /** Past every round stored as given. */
  private static final long FIRST_ID = 1000;

  /**
   * Whether {@link OpenSetInvariants} is checked between the rounds. It reads a round against the
   * one before it, whatever writes were lost in between and whatever a finding with no file does.
   */
  boolean checksRounds = true;

  /** Runs once a round has its verdict and before it writes anything, to lose a write by it. */
  Consumer<ReviewResult> beforeWrites = result -> {};

  /** The head the newest round reviewed. */
  String lastHead;

  /** The findings the newest round's status ids are positions in. */
  List<ReviewResponse.Finding> lastPrevious = List.of();

  /** Whether the rounds cannot read the finding rows when they load. */
  boolean losesReads;

  /** Whether the model reports the listed findings as unresolved, or says nothing about them. */
  boolean modelReports = true;

  /** Whose write access GitHub confirms; everyone's by default. */
  VerifiedWriters writers = KnownWriters.ALL;

  /** The head the next round reviews; a round reviewed on no named head gets one of its own. */
  private String head;

  /**
   * The content of each file at the head under review, as a version number; 0 when never pushed.
   */
  private Map<String, Integer> content = new HashMap<>();

  /** The files' content at each head a round reviewed. */
  private final Map<String, Map<String, Integer>> contentAt = new HashMap<>();

  /** The versions pushed so far, over all files, so two pushes never give the same content. */
  private int pushes;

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

  /**
   * The diff text the review read, which a decline's reason is checked against; none by default.
   */
  String diff = "";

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
    heads.add("stored " + stored.size());
    ids.add((long) stored.size());
    starts.add(nextRoundStart());
    started.put(ids.getLast(), starts.getLast());
    contentAt.put(heads.getLast(), Map.copyOf(content));
    post(round.findings(), heads.getLast());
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
    var storedIds = new ArrayList<>(ids).reversed();
    var rows = losesReads ? List.<FindingLedger.Row>of() : states.rows.values();
    var known =
        new StoredRounds(
            new PriorRounds(storedRounds, storedHeads, roundStarts(), roundEnds(), storedIds),
            comments,
            BOT);
    var unrecorded =
        UnrecordedFindings.of(
            rows, known, head == null ? "round " + (results.size() + 1) : head, started::get);
    unplaced = Set.copyOf(unrecorded.unplaced());
    var priorRounds = unrecorded.before(storedRounds, UnrecordedFindings.Round::response);
    var roundJsons = unrecorded.before(jsons, round -> analyzer.asStoredJson(round.asRaised()));
    var paths = new TreeSet<String>();
    priorRounds.forEach(
        round ->
            Stream.concat(round.findings().stream(), round.unrecordedFindings().stream())
                .filter(f -> f.file() != null)
                .forEach(f -> paths.add(f.file())));
    raised.stream().filter(f -> f.file() != null).forEach(f -> paths.add(f.file()));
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
    var priorHeads = unrecorded.before(storedHeads, UnrecordedFindings.Round::head);
    var now = Map.copyOf(content);
    DiffLineResolver.RoundChanges unchanged =
        new DiffLineResolver.RoundChanges() {
          @Override
          public FileChange since(int round, String path) {
            return round < 0 ? FileChange.UNKNOWN : sinceHead(priorHeads.get(round), path);
          }

          @Override
          public FileChange sinceHead(String base, String path) {
            var then = contentAt.get(base);
            if (then == null) {
              return FileChange.UNKNOWN;
            }
            return then.getOrDefault(path, 0).equals(now.getOrDefault(path, 0))
                ? FileChange.UNCHANGED
                : FileChange.CHANGED;
          }
        };
    return ReviewContextLoader.ReviewContext.builder(
            files,
            () -> new DiffLineResolver(shown, paths, DiffLineResolver.HeadFiles.NONE, unchanged))
        .diff(diff)
        .priorAiResponseJsons(roundJsons)
        .priorAiResponses(priorRounds)
        .firstVisibleReview(priorRounds.isEmpty())
        .roundId((long) results.size() + FIRST_ID)
        .priorRoundIds(unrecorded.before(storedIds, UnrecordedFindings.Round::id))
        .priorRoundStarts(unrecorded.before(roundStarts(), UnrecordedFindings.Round::start))
        .priorRoundEnds(unrecorded.before(roundEnds(), unknown -> null))
        .priorRoundHeads(priorHeads)
        .priorReviews(listedReviews())
        .priorReviewsRead(readsReviews)
        .inlineCommentsComplete(readsAllComments)
        .raisedAgain(known.raisedAgain(rows, started::get))
        .raisedHeads(known.raisedHeads(rows))
        .raisedBefore(known.raisedBefore(rows, started::get))
        .firstClosedOn(known.firstClosedOn(rows))
        .openBefore(FindingLedger.openKeys(rows))
        .declinedBefore(FindingLedger.declinedKeys(rows))
        .heldUntilPush(!unplaced.isEmpty())
        .openFindingsUnread(losesReads || !unplaced.isEmpty())
        .hasContext(!priorRounds.isEmpty())
        .previousAiResponseJson(
            jsons.isEmpty()
                ? null
                : roundJsons.get(FollowUpAnalyzer.previousRoundIndex(priorRounds)))
        .inlineComments(List.copyOf(comments))
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .conversationComments(List.copyOf(conversation))
        .build()
        .withVerifiedWriters(writers);
  }

  /** The reviews the round lists. */
  private List<GitHubReviewClient.ReviewResponse> listedReviews() {
    if (!readsReviews) {
      return List.of();
    }
    if (cutsReviews) {
      return NEWER_REVIEWS;
    }
    var listed = new ArrayList<>(reviews);
    if (losesReviewTime && !listed.isEmpty()) {
      listed.add(listed.removeLast().toBuilder().submittedAt(null).build());
    }
    return listed;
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
            screened, ctx.priorAiResponseJsons(), ctx.inlineComments(), BOT, writers, lineResolver);
    var uncleared =
        FollowUpAnalyzer.withoutConversationCleared(
            unanswered,
            ctx.priorAiResponses(),
            ConversationComments.of(ctx, BOT),
            lineResolver,
            BOT,
            writers);
    return FollowUpAnalyzer.withoutOpenThreadDuplicates(
        uncleared,
        ctx,
        lineResolver,
        VerdictBuilder.renameTargets(ctx.files()),
        BOT,
        (finding, round) -> SCAN.reportsCarriedStandInSecret(finding, round, lineResolver));
  }

  /** When each stored round started, newest first. */
  private List<Instant> roundStarts() {
    return new ArrayList<>(starts).reversed();
  }

  /** When each stored round ended, newest first: once its review was posted, and before a reply. */
  private List<Instant> roundEnds() {
    return roundStarts().stream()
        .map(start -> knowsEnds ? start.plus(22, ChronoUnit.HOURS).plusSeconds(1) : null)
        .toList();
  }

  /** When the next round starts, from which on it is one of the rounds so far. */
  private Instant nextRoundStart() {
    return FIRST_ROUND.plus(days++, ChronoUnit.DAYS);
  }

  private static final Instant FIRST_ROUND = Instant.parse("2026-01-01T00:00:00Z");

  /** So many hours before the next round starts, and after every round so far did. */
  private String beforeNextRound(int hours) {
    return FIRST_ROUND.plus(days, ChronoUnit.DAYS).minus(hours, ChronoUnit.HOURS).toString();
  }

  /** Runs one round raising {@code raised}, posts its threads and stores it. */
  ReviewResult round(List<ReviewResponse.Finding> raised) {
    var at = "round " + (results.size() + 1);
    var reviewed = head == null ? at : head;
    contentAt.put(reviewed, Map.copyOf(content));
    var start = nextRoundStart();
    started.put((long) results.size() + FIRST_ID, start);
    var ctx = context(raised);
    var guarded = guarded(ctx, raised);
    var result = build(ctx, guarded);
    lastHead = reviewed;
    if (!results.isEmpty() && checksRounds) {
      OpenSetInvariants.assertRoundFollows(
          results.getLast(), result, ctx.previousFindingsList(), mode, at);
    }
    if (checksRounds) {
      // A close whose response is lost binds no later round: none of them can know of it.
      closedEntries.check(
          results.isEmpty() || losesResponses ? null : results.getLast(),
          result,
          ctx.previousFindingsList(),
          guarded.findings(),
          at);
    }
    lastPrevious = ctx.previousFindingsList();
    beforeWrites.accept(result);
    recordRows(ctx, result, reviewed, at);
    post(guarded.findings(), reviewed);
    if (!losesResponses) {
      stored.add(
          storesUnreadable
              ? analyzer.parsePreviousResponses(List.of(SummaryCall.RESULT_NOT_STORED)).getFirst()
              : result.recordedResponse(guarded));
      heads.add(reviewed);
      ids.add((long) results.size() + FIRST_ID);
      starts.add(start);
    }
    results.add(result);
    return result;
  }

  /**
   * Writes the round's finding rows as the orchestrator does, and checks that the rows left open
   * are exactly the findings the round lists as open or holds its approval for. A write the test
   * loses is checked by the round after it.
   */
  private void recordRows(
      ReviewContextLoader.ReviewContext ctx, ReviewResult result, String reviewed, String at) {
    var prepared = states.prepare(request(reviewed), ctx, result);
    lastThreads = prepared.update().threads();
    lastMoved = prepared.moved(result);
    threads.unconfirmed = unresolvedThreads;
    var tried =
        addressed.resolve(
            "auth",
            request(reviewed),
            new AddressedThreads.Closes(
                ctx.previousFindingsList(),
                ctx.inlineCommentsRead(),
                result.previousStatuses(),
                lastThreads,
                Set.of()),
            root -> {});
    var pending = prepared.afterThreads(tried.unresolvedKeys());
    if (states.losesWrites) {
      assertThrows(IllegalStateException.class, () -> states.save(pending));
      return;
    }
    states.save(pending);
    if (losesReads) {
      // The round could not count what only a row knows, and its verdict says so.
      return;
    }
    var open = new TreeSet<>(OpenSetInvariants.openSet(result, mode).keySet());
    open.addAll(unplaced);
    assertEquals(open, states.openKeys(), at + ": open rows");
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

  /** Posts a thread for each finding rated for one, and the review of a round that has any. */
  private void post(List<ReviewResponse.Finding> kept, String reviewed) {
    if (kept.isEmpty()) {
      return;
    }
    if (postsSummary && results.isEmpty()) {
      var listed = kept.stream().map(f -> "- " + f.title()).collect(Collectors.joining("\n"));
      conversation.add(
          IssueComments.of(
              nextId++,
              PrSummaryGenerator.SUMMARY_MARKER + "\n" + listed,
              BOT_USER,
              "NONE",
              beforeNextRound(5)));
    }
    if (refusesReview) {
      // Its threads go with it.
      conversation.add(
          IssueComments.of(
              nextId++,
              ReadBackMarkers.REFUSED_REVIEW + "\nFindings below.",
              BOT_USER,
              "NONE",
              beforeNextRound(2)));
      return;
    }
    var review = nextId++;
    var threaded = 0;
    for (var i = 0; i < kept.size(); i++) {
      var finding = kept.get(i);
      if (Finding.fromAiResponse(finding).postsInline() && gitHubAccepts.test(finding)) {
        threaded++;
        var own = postsOneByOne ? nextId++ : review;
        if (postsOneByOne) {
          // GitHub wraps a comment posted alone in a review of its own, with no text.
          addReview(own, null, reviewed, beforeNextRound(4));
        }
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
                .originalCommitId(reviewed)
                // Attached to the review before it is submitted, as batched threads are.
                .createdAt(beforeNextRound(4))
                .pullRequestReviewId(own)
                .build());
      }
    }
    if (!postsOneByOne || threaded < kept.size()) {
      addReview(review, "Findings below.", reviewed, beforeNextRound(2));
    }
  }

  private void addReview(long id, String body, String reviewed, String time) {
    reviews.add(
        GitHubReviewClient.ReviewResponse.builder(id)
            .body(body)
            .state("COMMENTED")
            .commitId(reviewed)
            .user(BOT_USER)
            .submittedAt(time)
            .build());
  }

  /** Deletes the bot's threads for {@code finding}, with their replies, from the pull request. */
  void deleteThreads(ReviewResponse.Finding finding) {
    var roots = threadsOf(finding);
    comments.removeIf(c -> roots.contains(c.id()) || roots.contains(c.inReplyToId()));
  }

  /** A push that takes {@code path} out of the pull request's diff. */
  void pushWithout(String path) {
    push(path);
    left.add(path);
  }

  /** A push that changes {@code path}: it reads as changed since every round stored so far. */
  void push(String path) {
    head = null;
    content.put(path, ++pushes);
  }

  /** The rounds that follow review {@code name}: a new head, or one a force-push brings back. */
  void checkOut(String name) {
    head = name;
    content = new HashMap<>(contentAt.getOrDefault(name, content));
  }

  /** A maintainer's reply on the first thread of {@code finding}. */
  void reply(ReviewResponse.Finding finding, String body) {
    replyOn(threadsOf(finding).getFirst(), finding, body);
  }

  /**
   * A maintainer's {@code @thrillhousebot resolved} on the newest thread of {@code finding}, which
   * closes its row outside a round.
   */
  void resolvedByReply(ReviewResponse.Finding finding) {
    replyOnNewest(finding, "@thrillhousebot resolved");
    try {
      states.closeByReply(request("reply").scope(), "owner/repo", 1, key(finding));
    } catch (IllegalStateException _) {
      assertTrue(states.losesWrites, "only a refused write leaves the row as it was");
    }
  }

  /** A maintainer's reply on the newest thread of {@code finding}. */
  void replyOnNewest(ReviewResponse.Finding finding, String body) {
    replyOn(threadsOf(finding).getLast(), finding, body);
  }

  private void replyOn(long root, ReviewResponse.Finding finding, String body) {
    comments.add(
        GitHubReviewClient.PullRequestComment.builder(nextId++)
            .inReplyToId(root)
            .path(finding.file())
            .body(body)
            .user(MAINTAINER)
            .authorAssociation("OWNER")
            .build());
  }

  /** The root comments of the threads opened for {@code finding}, oldest first. */
  List<Long> threadsOf(ReviewResponse.Finding finding) {
    return comments.stream()
        .filter(c -> c.inReplyToId() == null && c.body().contains("key=" + key(finding)))
        .map(GitHubReviewClient.PullRequestComment::id)
        .toList();
  }

  /** The root comments of the threads of {@code finding} that are still open. */
  Set<Long> openThreadsOf(ReviewResponse.Finding finding) {
    return threads.openAmong(threadsOf(finding));
  }

  /** A maintainer's comment on the pull request conversation. */
  void say(String body) {
    // Written after the newest round posted its review, as a comment on it is.
    sayAt(beforeNextRound(1), body);
  }

  /** As {@link #say}, while the newest round ran: it had not posted anything yet. */
  void sayWhileItRan(String body) {
    sayAt(beforeNextRound(23), body);
  }

  /** As {@link #say}, with the newest round's threads attached to a review not yet submitted. */
  void sayBeforeItWasSubmitted(String body) {
    sayAt(beforeNextRound(3), body);
  }

  /** As {@link #say}, just after the next round starts, which reads the comment. */
  void sayAsTheNextStarts(String body) {
    sayAt(FIRST_ROUND.plus(days, ChronoUnit.DAYS).plusSeconds(5).toString(), body);
  }

  /** As {@link #say}, seconds after what the newest round raised appeared. */
  void sayAtOnce(String body) {
    sayAt(Instant.parse(beforeNextRound(2)).plusSeconds(3).toString(), body);
  }

  private void sayAt(String time, String body) {
    conversation.add(IssueComments.of(nextId++, body, MAINTAINER, "OWNER", time));
  }

  /** The bot's threads deleted from the pull request, or left out of a read that was cut off. */
  void forgetThreads() {
    comments.clear();
  }

  /** The reviews so far pushed out of the listing by newer ones. */
  void forgetReviews() {
    reviews.clear();
  }

  /** The conversation as a round sees it once the maintainers' comments were deleted. */
  void forgetConversation() {
    conversation.removeIf(comment -> comment.user() != BOT_USER);
  }

  /** The review threads as a round sees them once every reply on them was deleted. */
  void forgetReplies() {
    comments.removeIf(comment -> comment.inReplyToId() != null);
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
