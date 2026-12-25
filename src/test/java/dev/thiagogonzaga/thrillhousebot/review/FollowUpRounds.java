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
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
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

  /** The root comments of the threads the newest round was handed for {@code finding}. */
  Set<Long> handedOn(ReviewResponse.Finding finding) {
    return lastThreads.stream()
        .filter(threads -> key(finding).equals(threads.key()))
        .flatMap(threads -> threads.rootIds().stream())
        .collect(Collectors.toSet());
  }

  /** The findings with no file the newest round holds its approval for, by key. */
  private Set<String> unplaced = Set.of();

  /** Whether the newest round had anything to tell the pull request. */
  boolean lastMoved;

  /** Whether the rounds end without their response stored, as when the process stops there. */
  boolean losesResponses;

  /** The head of each stored round. */
  private final List<String> heads = new ArrayList<>();

  /** The review session of each stored round: ids only ever grow, and a lost round uses one up. */
  private final List<Long> ids = new ArrayList<>();

  /** When each stored round started. */
  private final List<Instant> starts = new ArrayList<>();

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

  /** The files at the head under review, by the id each keeps whatever it is called. */
  private Map<String, Held> files = new HashMap<>();

  /** The files the pull request opened with nothing said of them, each called by its id. */
  private final Set<String> unsaid = new TreeSet<>();

  /** Every name a file ever had. */
  private final Set<String> everNamed = new HashSet<>();

  /**
   * One file at one head.
   *
   * @param name what it is called there; {@code null} when it is not there
   * @param written how many times it was written anew: two of them are no rename of each other
   * @param version the push that last edited it; 0 when none did
   */
  private record Held(String name, int written, int version) {

    Held named(String other) {
      return new Held(other, written, version);
    }

    GitTrees.Blob blob(String id, boolean binary) {
      var lines = new ArrayList<String>();
      for (var i = 0; i < 20; i++) {
        lines.add("line " + i + " of " + id + " as written " + written);
      }
      lines.set(version % lines.size(), "edited by push " + version);
      return new GitTrees.Blob(lines, binary);
    }
  }

  /**
   * The files at one head.
   *
   * @param line the line of history the head is on: a force-push starts another, and GitHub says
   *     two heads that are not on one line have diverged
   */
  private record Tree(Map<String, Held> files, int line) {

    Tree {
      files = Map.copyOf(files);
    }
  }

  /** The files at each head a round reviewed. */
  private final Map<String, Tree> treeAt = new HashMap<>();

  private int line;

  /** The file each copy is of, by the copy's name; there from the next head reviewed on. */
  private final Map<String, String> copies = new HashMap<>();

  /** The files a push created, which no head before it has. */
  private final Set<String> created = new HashSet<>();

  /** What the base branch has of a file of {@link #inBase}, when not the first version of it. */
  private final Map<String, Held> atBase = new HashMap<>();

  /** The versions pushed so far, over all files, so two pushes never give the same content. */
  private int pushes;

  /** The blocking mode {@link #verdicts} builds under, which the open set is listed under. */
  private final BlockingStrictness mode;

  private final OpenSetInvariants.ClosedEntries closedEntries;

  /**
   * The patch of each file whose lines the diff shows, by path; a file with none shows no line. A
   * file a push took out of the diff shows nothing, whatever this holds.
   */
  final Map<String, String> patches = new HashMap<>();

  /** The files GitHub lists with counted lines and no patch, as a diff too large to display. */
  final Set<String> tooLarge = new HashSet<>();

  /** The files GitHub lists with neither lines counted nor a patch, as a binary file. */
  final Set<String> binary = new HashSet<>();

  /** The files the base branch has, by id, under the name they had first. */
  final Set<String> inBase = new HashSet<>();

  /** Those of either kind that the pull request removes. */
  final Set<String> removed = new HashSet<>();

  /** The files at the head under review; none can be read by default. */
  DiffLineResolver.HeadFiles headFiles = DiffLineResolver.HeadFiles.NONE;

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
    treeAt.put(heads.getLast(), new Tree(files, line));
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
    var storedIds = new ArrayList<>(ids).reversed();
    var unrecorded =
        UnrecordedFindings.of(
            losesReads ? List.of() : states.rows.values(),
            new StoredRounds(
                new PriorRounds(storedRounds, storedHeads, roundStarts(), storedIds),
                comments,
                BOT),
            head == null ? "round " + (results.size() + 1) : head);
    unplaced = Set.copyOf(unrecorded.unplaced());
    var priorRounds = unrecorded.before(storedRounds, UnrecordedFindings.Round::response);
    var roundJsons = unrecorded.before(jsons, round -> analyzer.asStoredJson(round.asRaised()));
    Stream.concat(
            priorRounds.stream()
                .flatMap(
                    round ->
                        Stream.concat(
                            round.findings().stream(), round.unrecordedFindings().stream())),
            raised.stream())
        .map(ReviewResponse.Finding::file)
        .filter(file -> file != null && !everNamed.contains(file))
        .forEach(unsaid::add);
    var now = new Tree(files, line);
    var tree = named(now);
    removed.forEach(tree::remove);
    copies.forEach((name, id) -> tree.put(name, tree.get(now.files().get(id).name())));
    var files = GitTrees.differences(baseTree(), tree).stream().map(this::shown).toList();
    var shown = new HashMap<String, String>();
    files.stream().filter(f -> f.patch() != null).forEach(f -> shown.put(f.filename(), f.patch()));
    var withoutPatch =
        ReviewDiffFormatter.withoutPatch(
            files.stream().filter(file -> isWithoutPatch(idOf(file.filename()))).toList());
    var priorHeads = unrecorded.before(storedHeads, UnrecordedFindings.Round::head);
    var request = request(head == null ? "round " + (results.size() + 1) : head);
    var compared =
        RoundFileChanges.of(
            comparing(now, tree),
            "auth",
            "owner",
            "repo",
            request.commitSha(),
            new RoundFileChanges.Rounds(priorHeads, priorHeads.size()));
    states.losesReads = losesReads;
    var changes = states.roundChanges(request, priorHeads, files, compared);
    var paths = files.stream().map(FileDiff::filename).toList();
    return ReviewContextLoader.ReviewContext.builder(
            files, () -> new DiffLineResolver(shown, paths, withoutPatch, headFiles, changes))
        .diff(diff)
        .priorAiResponseJsons(roundJsons)
        .priorAiResponses(priorRounds)
        .firstVisibleReview(priorRounds.isEmpty())
        .roundId((long) results.size() + FIRST_ID)
        .priorRoundIds(unrecorded.before(storedIds, UnrecordedFindings.Round::id))
        .priorRoundStarts(unrecorded.before(roundStarts(), round -> Instant.EPOCH))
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

  /** The files of {@code tree} by the name each has there. */
  private Map<String, GitTrees.Blob> named(Tree tree) {
    var byName = new TreeMap<String, GitTrees.Blob>();
    Stream.concat(
            files.keySet().stream(), Stream.concat(tree.files().keySet().stream(), unsaid.stream()))
        .distinct()
        .filter(id -> tree.files().containsKey(id) || !created.contains(id))
        .forEach(
            id -> {
              var held = tree.files().getOrDefault(id, new Held(id, 0, 0));
              if (held.name() != null) {
                byName.put(held.name(), held.blob(id, binary.contains(id)));
              }
            });
    return byName;
  }

  private Map<String, GitTrees.Blob> baseTree() {
    var byName = new TreeMap<String, GitTrees.Blob>();
    Stream.concat(inBase.stream(), removed.stream())
        .distinct()
        .forEach(
            id -> {
              var held = atBase.getOrDefault(id, new Held(id, 0, 0));
              byName.put(held.name(), held.blob(id, binary.contains(id)));
            });
    return byName;
  }

  /** {@code file} with the patch the pull request shows of it, if any. */
  private FileDiff shown(FileDiff file) {
    var id = idOf(file.filename());
    return file.toBuilder().patch(isWithoutPatch(id) ? null : patches.get(id)).build();
  }

  /** Whether GitHub lists the file {@code id} without a patch, whatever {@link #patches} holds. */
  private boolean isWithoutPatch(String id) {
    return tooLarge.contains(id) || binary.contains(id);
  }

  /** The file called {@code path} at the head under review, else the one first called that. */
  String idOf(String path) {
    return files.entrySet().stream()
        .filter(file -> path.equals(file.getValue().name()))
        .map(Map.Entry::getKey)
        .findFirst()
        .orElse(path);
  }

  /**
   * GitHub comparing the head of an earlier round to {@code now}, whose files are {@code atHead};
   * it knows no other head.
   */
  private GitHubPullRequestClient comparing(Tree now, Map<String, GitTrees.Blob> atHead) {
    // No mock: a test may build a context in the middle of stubbing one of its own.
    return (GitHubPullRequestClient)
        Proxy.newProxyInstance(
            GitHubPullRequestClient.class.getClassLoader(),
            new Class<?>[] {GitHubPullRequestClient.class},
            (proxy, method, arguments) -> {
              var then =
                  "compareCommits".equals(method.getName()) ? treeAt.get(arguments[4]) : null;
              if (then == null) {
                throw new IllegalStateException("no such commit");
              }
              return new GitHubPullRequestClient.CompareResponse(
                  1,
                  GitTrees.differences(named(then), atHead),
                  then.line() == now.line() ? "ahead" : "diverged");
            });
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
            ctx.priorRoundStarts(),
            ctx.conversationComments(),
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
    treeAt.put(reviewed, new Tree(files, line));
    var start = nextRoundStart();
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
    post(guarded.findings());
    if (!losesResponses) {
      stored.add(result.recordedResponse(guarded));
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
    var pending = prepared.afterThreads(unresolvedThreads);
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
        tooLarge.isEmpty()
            ? PLAN
            : DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
                .patchlessFiles(List.copyOf(tooLarge))
                .build(),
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
                .createdAt(beforeNextRound(2))
                .build());
      }
    }
  }

  /** A push that takes {@code path} out of the pull request. */
  void pushWithout(String path) {
    change(path, held -> held.named(null));
  }

  /** The base branch has the file {@code path} as it is, so the pull request does not list it. */
  void leavesTheListing(String path) {
    var id = idOf(path);
    inBase.add(id);
    atBase.put(id, files.get(id));
  }

  /** A push that changes {@code path}: it reads as changed since every round stored so far. */
  void push(String path) {
    change(path, held -> new Held(held.name(), held.written(), ++pushes));
  }

  /** A push that writes {@code path} anew: git takes neither text for a version of the other. */
  void rewrite(String path) {
    change(path, held -> new Held(held.name(), held.written() + 1, ++pushes));
  }

  /** A push that gives {@code path} the content the base branch has. */
  void restore(String path) {
    change(path, held -> new Held(held.name(), 0, 0));
  }

  /** A push that moves the file {@code path} to {@code name} and changes nothing in it. */
  void move(String path, String name) {
    change(path, held -> held.named(name));
  }

  /** A push after which each of two files has the other's name, neither changed. */
  void swap(String path, String other) {
    var id = idOf(path);
    var otherId = idOf(other);
    changeFile(id, held -> held.named(other));
    changeFile(otherId, held -> held.named(path));
  }

  /**
   * A push that adds a file called {@code name}, which another may have been called before.
   *
   * @return its id, which {@link #patches} and the listings know it by
   */
  String create(String name) {
    var id = name + "#" + ++pushes;
    created.add(id);
    changeFile(id, held -> new Held(name, 0, pushes));
    return id;
  }

  /** A push that adds a file called {@code name} with what {@code path} holds. */
  void copy(String path, String name) {
    copies.put(name, idOf(path));
    head = null;
  }

  /**
   * The base branch has another file called {@code path}, which the pull request moved to {@code
   * name} before it was ever reviewed, so what it has at {@code path} is a new one.
   *
   * @return the id of the other file
   */
  String movedAwayBefore(String path, String name) {
    var id = path + "#base";
    inBase.add(id);
    atBase.put(id, new Held(path, 0, 0));
    changeFile(id, held -> new Held(name, 0, ++pushes));
    return id;
  }

  /** A force-push: GitHub no longer reads the head as ahead of any reviewed so far. */
  void forcePush() {
    head = null;
    line++;
  }

  private void change(String path, UnaryOperator<Held> push) {
    changeFile(idOf(path), push);
  }

  private void changeFile(String id, UnaryOperator<Held> push) {
    head = null;
    var held = push.apply(files.getOrDefault(id, new Held(id, 0, 0)));
    files.put(id, held);
    everNamed.add(id);
    if (held.name() != null) {
      everNamed.add(held.name());
    }
  }

  /** The rounds that follow review {@code name}: a new head, or one a force-push brings back. */
  void checkOut(String name) {
    head = name;
    var tree = treeAt.getOrDefault(name, new Tree(files, line));
    files = new HashMap<>(tree.files());
    line = tree.line();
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

  /** A maintainer's comment on the pull request conversation. */
  void say(String body) {
    // Written after the newest stored round started, as a comment on its review is.
    conversation.add(IssueComments.of(nextId++, body, MAINTAINER, "OWNER", beforeNextRound(1)));
  }

  /** The conversation as a round sees it once its comments were deleted. */
  void forgetConversation() {
    conversation.clear();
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
