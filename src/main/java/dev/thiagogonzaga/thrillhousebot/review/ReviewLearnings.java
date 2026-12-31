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

import dev.thiagogonzaga.thrillhousebot.LogSafe;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubUrls;
import dev.thiagogonzaga.thrillhousebot.github.InstallationRepository;
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkiverse.githubapp.GitHubClientProvider;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.kohsuke.github.GHRepository;

/**
 * Cross-review learnings (#38): what the review remembers of a repository's maintainers, and the
 * three places that memory is touched.
 *
 * <ul>
 *   <li><b>Capture</b> ({@link #captureSurvivingDeclines}) runs after a review is posted. A prior
 *       finding the round recorded {@code justified}, whose decline passes {@link
 *       FollowUpAnalyzer#survivingDeclines} — the #169 re-check plus the stricter bar a durable
 *       memory needs — and whose author holds write access, is stored with its reason.
 *   <li><b>Recall</b> ({@link #promptSection}) runs before the review call. The active learnings of
 *       the same installation and repository are ranked by how close their file is to the files the
 *       pull request changes, and the best ones, bounded in count and characters, ride the review
 *       call's trailing guidance as a fenced list.
 *   <li><b>Governance</b> ({@link #rememberConvention}, and the list/retract reads the comment
 *       commands and dashboard use) lets a maintainer add, see and take back what is remembered.
 * </ul>
 *
 * <p>Everything here is best-effort: a database or GitHub failure is logged and the review goes on
 * exactly as it would with the feature off.
 */
@ApplicationScoped
public class ReviewLearnings {

  private static final String STATUS_JUSTIFIED = "justified";

  /** Name segments that make a file a container build file, in any position of its name. */
  private static final Set<String> CONTAINER_FILE_SEGMENTS = Set.of("dockerfile", "containerfile");

  /** Make build files: the two names make reads by default, and included {@code *.mk} files. */
  private static final Set<String> MAKEFILE_NAMES = Set.of("makefile", "gnumakefile", "mk");

  /**
   * Terminal extensions that make a file ABOUT a container build file rather than one: {@code
   * Dockerfile.md} is documentation and takes the {@code md} type.
   */
  private static final Set<String> DOCUMENTARY_EXTENSIONS =
      Set.of("md", "markdown", "txt", "rst", "adoc", "html");

  /** The switches and caps, from {@link ThrillhouseConfig.LearningsConfig}. */
  record Settings(boolean enabled, int maxPerRepo, int promptMaxItems, int promptMaxChars) {}

  private final ReviewLearningService store;
  private final FollowUpAnalyzer followUpAnalyzer;
  private final BotIdentity botIdentity;
  private final GitHubClientProvider clientProvider;
  private final Settings settings;

  @Inject
  public ReviewLearnings(
      ReviewLearningService store,
      FollowUpAnalyzer followUpAnalyzer,
      BotIdentity botIdentity,
      GitHubClientProvider clientProvider,
      ThrillhouseConfig config) {
    this(
        store,
        followUpAnalyzer,
        botIdentity,
        clientProvider,
        new Settings(
            config.review().learnings().enabled(),
            config.review().learnings().maxPerRepo(),
            config.review().learnings().promptMaxItems(),
            config.review().learnings().promptMaxChars()));
  }

  /** Visible for tests: the switches and caps are passed directly. */
  ReviewLearnings(
      ReviewLearningService store,
      FollowUpAnalyzer followUpAnalyzer,
      BotIdentity botIdentity,
      GitHubClientProvider clientProvider,
      Settings settings) {
    this.store = store;
    this.followUpAnalyzer = followUpAnalyzer;
    this.botIdentity = botIdentity;
    this.clientProvider = clientProvider;
    this.settings = settings;
  }

  /** Whether the store is switched on for this deployment. */
  public boolean enabled() {
    return settings.enabled();
  }

  /** Active learnings a repository may hold. */
  public int maxPerRepo() {
    return settings.maxPerRepo();
  }

  // --- recall ---------------------------------------------------------------------------------

  /**
   * The unfenced list of prior maintainer decisions relevant to {@code changedPaths}, or blank when
   * the feature is off, the repository has none, or the store could not be read. The caller fences
   * it; see {@link ReviewPromptAssembler#learningsSection}.
   */
  public String promptSection(
      RepoScope scope, String owner, String repo, List<String> changedPaths) {
    return recall(scope, owner, repo, changedPaths).section();
  }

  /** For a caller with no pull request at hand: no file's content is withheld. */
  private static final Predicate<String> NOTHING_WITHHELD = path -> false;

  /** The same bounded selection feeds both the prompt and the deterministic decline check. */
  public record Recall(String section, List<ReviewLearningService.LearningView> selected) {
    public static final Recall EMPTY = new Recall("", List.of());

    public Recall {
      selected = List.copyOf(selected);
    }
  }

  public Recall recall(RepoScope scope, String owner, String repo, List<String> changedPaths) {
    return recall(scope, owner + "/" + repo, changedPaths, NOTHING_WITHHELD);
  }

  /**
   * {@link #recall(RepoScope, String, String, List)} for a pull request with {@code withheld}
   * files. The selection is the stored learnings as they are, which the decline check reads; only
   * the section a model is given holds a reduced title.
   */
  public Recall recall(
      RepoScope scope, String repository, List<String> changedPaths, Predicate<String> withheld) {
    if (!settings.enabled()) {
      return Recall.EMPTY;
    }
    try {
      var active = store.listActive(scope, settings.maxPerRepo());
      var selected =
          select(active, changedPaths, settings.promptMaxItems(), settings.promptMaxChars());
      return new Recall(render(selected, withheld), selected);
    } catch (RuntimeException e) {
      Log.warnf(e, "Could not read review learnings for %s (continuing without)", repository);
      return Recall.EMPTY;
    }
  }

  /**
   * The learnings to show, most relevant first, bounded by {@code maxItems} and by {@code maxChars}
   * of rendered text. Relevance is the closeness of the learning's file to a changed file ({@link
   * #relevance}); a learning no changed file comes near is left out, and ties go to the newest. A
   * learning too long for the characters left is skipped rather than ending the list, so one long
   * entry does not crowd out shorter ones. One carrying a credential-shaped value is never shown,
   * even though capture already refuses those — the patterns may have grown since it was stored.
   */
  static List<ReviewLearningService.LearningView> select(
      List<ReviewLearningService.LearningView> active,
      List<String> changedPaths,
      int maxItems,
      int maxChars) {
    var paths = changedPaths == null ? Set.<String>of() : new HashSet<>(changedPaths);
    var dirs = new HashSet<String>();
    var types = new HashSet<String>();
    for (var path : paths) {
      dirs.add(directoryOf(path));
      types.add(typeOf(path));
    }
    // Scored once per learning, so the sort compares stored scores instead of re-deriving them.
    var ranked =
        active.stream()
            .filter(l -> !carriesCredential(l))
            .map(l -> new Scored(l, relevance(l, paths, dirs, types)))
            .filter(scored -> scored.score() > 0)
            .sorted(
                Comparator.comparingInt(Scored::score)
                    .reversed()
                    .thenComparing(
                        scored -> scored.learning().createdAt(), Comparator.reverseOrder()))
            .map(Scored::learning)
            .toList();
    var chosen = new ArrayList<ReviewLearningService.LearningView>();
    var used = 0;
    for (var learning : ranked) {
      if (chosen.size() >= maxItems) {
        break;
      }
      var length = entry(learning).length() + 1;
      if (used + length <= maxChars) {
        chosen.add(learning);
        used += length;
      }
    }
    return chosen;
  }

  /** Whether any replayed field of the learning — text, title or path — is credential-shaped. */
  private static boolean carriesCredential(ReviewLearningService.LearningView learning) {
    return LearningText.containsCredential(learning.text())
        || LearningText.containsCredential(learning.findingTitle())
        || LearningText.containsCredential(learning.path());
  }

  private record Scored(ReviewLearningService.LearningView learning, int score) {}

  /**
   * How close a learning is to this pull request: 3 for a changed file itself, 2 for a file in the
   * same directory as one, or for a repository-wide convention, 1 for a file of a changed file's
   * type ({@link #typeOf}), 0 otherwise. A platform fact learned on one Java file (GitHub review
   * threads are flat) still reaches a pull request that changes other Java files, a decline about
   * one Dockerfile reaches a pull request that changes another (#940), while a decline about a
   * workflow file stays out of a documentation-only change.
   */
  static int relevance(
      ReviewLearningService.LearningView learning,
      Set<String> paths,
      Set<String> dirs,
      Set<String> types) {
    var path = learning.path();
    if (path == null || path.isBlank()) {
      return 2;
    }
    if (paths.contains(path)) {
      return 3;
    }
    if (dirs.contains(directoryOf(path))) {
      return 2;
    }
    var type = typeOf(path);
    return !type.isEmpty() && types.contains(type) ? 1 : 0;
  }

  private static String directoryOf(String path) {
    var slash = path.lastIndexOf('/');
    return slash < 0 ? "" : path.substring(0, slash);
  }

  /**
   * The file type a learning is matched by at rank 1, lowercased; blank when the file has none.
   *
   * <ul>
   *   <li>A container build file in any spelling ({@code Dockerfile}, {@code Dockerfile.prod},
   *       {@code prod.Dockerfile}, {@code Containerfile}) is {@code dockerfile}. {@code
   *       Dockerfile.prod} has the extension {@code prod}, which says which image, not what kind of
   *       file, so the name segment wins over the extension; a documentary extension ({@code
   *       Dockerfile.md}) still wins over the name.
   *   <li>{@code Makefile}, {@code GNUmakefile} and {@code *.mk} are {@code makefile}.
   *   <li>Any other name without a dot is its own type: {@code Jenkinsfile}, {@code Procfile},
   *       {@code CODEOWNERS}, {@code LICENSE}. Such a name is a fixed, well-known file whose format
   *       the name defines, so two files of that name are the same kind of file.
   *   <li>Otherwise the extension ({@code A.java} is {@code java}).
   *   <li>A dotfile with no further dot ({@code .env}, {@code .gitignore}) has no type, as before
   *       #940: the directory rank already reaches it, and its name is not a format shared across
   *       directories the way a Dockerfile's is.
   * </ul>
   */
  static String typeOf(String path) {
    var name = path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
    var dot = name.lastIndexOf('.');
    if (dot == 0) {
      return "";
    }
    var extension = dot < 0 ? name : name.substring(dot + 1);
    if (!DOCUMENTARY_EXTENSIONS.contains(extension)) {
      for (var segment : name.split("\\.")) {
        if (CONTAINER_FILE_SEGMENTS.contains(segment)) {
          return "dockerfile";
        }
      }
    }
    return MAKEFILE_NAMES.contains(extension) ? "makefile" : extension;
  }

  /** The chosen learnings as the lines the prompt carries; blank when there are none. */
  static String render(List<ReviewLearningService.LearningView> chosen) {
    return render(chosen, NOTHING_WITHHELD);
  }

  /** {@link #render(List)} for a pull request with {@code withheld} files. */
  static String render(
      List<ReviewLearningService.LearningView> chosen, Predicate<String> withheld) {
    if (chosen.isEmpty()) {
      return "";
    }
    var sb = new StringBuilder();
    for (var learning : chosen) {
      sb.append(entry(learning, withheld)).append('\n');
    }
    return sb.toString().stripTrailing();
  }

  /** One learning as two lines: what it is about, then the maintainer's words. */
  static String entry(ReviewLearningService.LearningView learning) {
    return entry(learning, NOTHING_WITHHELD);
  }

  /**
   * {@link #entry(ReviewLearningService.LearningView)} for a pull request with {@code withheld}
   * files: the title of a finding declined on one is a model's words about lines it was shown then,
   * so it is given as {@link WithheldFiles#titleForPrompt} leaves it (#1959).
   */
  static String entry(ReviewLearningService.LearningView learning, Predicate<String> withheld) {
    var head = new StringBuilder("- [L").append(learning.id()).append("] ");
    if (ReviewLearning.KIND_DECLINE.equals(learning.kind())) {
      if (learning.findingTitle() == null || learning.findingTitle().isBlank()) {
        head.append("Declined an untitled finding");
      } else {
        var title =
            withheld.test(learning.path())
                ? WithheldFiles.titleForPrompt(learning.findingTitle())
                : learning.findingTitle();
        head.append("Declined finding \"").append(title).append('"');
      }
      if (learning.findingRisk() != null) {
        head.append(" (").append(learning.findingRisk()).append(')');
      }
    } else {
      head.append("Convention");
    }
    head.append(" on ")
        .append(learning.path() == null ? "the whole repository" : learning.path())
        .append(" — @")
        .append(learning.author())
        .append(", PR #")
        .append(learning.sourcePrNumber())
        .append(":\n  ")
        .append(learning.text());
    return head.toString();
  }

  // --- capture --------------------------------------------------------------------------------

  /** Everything {@link #captureSurvivingDeclines} reads off one finished review. */
  public record DeclineCapture(
      String auth,
      RepoScope scope,
      String owner,
      String repo,
      int prNumber,
      List<ReviewResponse.Finding> previous,
      List<ReviewResult.PreviousFindingStatus> statuses,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      List<GitHubCommentClient.IssueComment> conversationComments,
      VerifiedWriters verifiedWriters,
      Supplier<String> reviewedCode) {

    public DeclineCapture {
      verifiedWriters = verifiedWriters == null ? VerifiedWriters.none() : verifiedWriters;
      previous = previous == null ? List.of() : List.copyOf(previous);
      statuses = statuses == null ? List.of() : List.copyOf(statuses);
      inlineComments = inlineComments == null ? List.of() : List.copyOf(inlineComments);
      conversationComments =
          conversationComments == null ? List.of() : List.copyOf(conversationComments);
    }
  }

  /**
   * Stores this round's surviving declines as learnings; returns how many new ones were stored.
   * Every contributing author's write access is confirmed against the collaborator-permission API,
   * not just the comment's author association (a {@code MEMBER} of the organization may hold only
   * read access to the repository), because a learning outlives the pull request it was taught on.
   */
  public int captureSurvivingDeclines(DeclineCapture capture) {
    if (!settings.enabled()) {
      return 0;
    }
    var justified =
        capture.statuses().stream()
            .filter(s -> STATUS_JUSTIFIED.equalsIgnoreCase(s.status()))
            .toList();
    if (justified.isEmpty()) {
      return 0;
    }
    // An earlier round's standing decline names no finding by id; it is read off its own thread
    // (#958). Every other one is read by its id in the previous round.
    var surviving =
        new ArrayList<>(
            followUpAnalyzer.survivingDeclines(
                capture.previous(),
                justified.stream()
                    .filter(s -> !s.fromEarlierRound())
                    .map(ReviewResult.PreviousFindingStatus::id)
                    .toList(),
                capture.inlineComments(),
                capture.conversationComments(),
                botIdentity,
                capture.verifiedWriters(),
                capture.reviewedCode()));
    surviving.addAll(
        followUpAnalyzer.survivingEarlierRoundDeclines(
            justified,
            capture.inlineComments(),
            botIdentity,
            capture.verifiedWriters(),
            capture.reviewedCode()));
    if (surviving.isEmpty()) {
      return 0;
    }
    var resolved =
        InstallationRepository.resolve(
            clientProvider,
            capture.scope().installationId(),
            capture.owner(),
            capture.repo(),
            e ->
                Log.debugf(
                    e, "Could not resolve repository %s/%s", capture.owner(), capture.repo()));
    if (resolved.isEmpty()) {
      return 0;
    }
    var repository = resolved.get();
    var permissionCache = new HashMap<String, Boolean>();
    var stored = 0;
    for (var i = 0; i < surviving.size() && !Thread.currentThread().isInterrupted(); i++) {
      var decline = surviving.get(i);
      // Every login whose words are stored must hold write access, not only the first.
      if (!decline.contributors().stream()
          .allMatch(login -> hasWriteAccess(repository, login, permissionCache))) {
        continue;
      }
      var finding = decline.finding();
      var outcome = store.save(declineInput(capture, decline), settings.maxPerRepo());
      Log.infof(
          "Learning from the decline of '%s' (%s) on %s/%s #%d: %s",
          LogSafe.oneLine(finding.title()),
          LogSafe.oneLine(finding.file()),
          capture.owner(),
          capture.repo(),
          capture.prNumber(),
          outcome);
      if (outcome == ReviewLearningService.RecordOutcome.STORED) {
        stored++;
      }
    }
    return stored;
  }

  private static ReviewLearningService.LearningInput declineInput(
      DeclineCapture capture, FollowUpAnalyzer.SurvivingDecline decline) {
    var finding = decline.finding();
    return new ReviewLearningService.LearningInput(
        capture.scope(),
        capture.owner() + "/" + capture.repo(),
        ReviewLearning.KIND_DECLINE,
        finding.title(),
        finding.risk(),
        finding.file(),
        decline.reason(),
        capture.prNumber(),
        sourceUrl(capture, decline),
        decline.author());
  }

  private boolean hasWriteAccess(
      GHRepository repository, String login, Map<String, Boolean> permissionCache) {
    return permissionCache.computeIfAbsent(
        login.toLowerCase(Locale.ROOT),
        ignored ->
            InstallationRepository.mayAct(
                repository,
                login,
                e ->
                    Log.debugf(
                        e,
                        "Could not confirm @%s's access on %s/%s; not learning from their decline",
                        login,
                        repository.getOwnerName(),
                        repository.getName())));
  }

  private static String sourceUrl(DeclineCapture capture, FollowUpAnalyzer.SurvivingDecline d) {
    return pullRequestUrl(capture.owner(), capture.repo(), capture.prNumber())
        + (d.onThread() ? "#discussion_r" : "#issuecomment-")
        + d.sourceCommentId();
  }

  static String pullRequestUrl(String owner, String repo, int prNumber) {
    return GitHubUrls.pullRequest(owner, repo, prNumber);
  }

  // --- governance -----------------------------------------------------------------------------

  /**
   * Stores an explicit {@code /remember} convention. The caller has already confirmed the author
   * holds write access; the text is the maintainer's own words after the command.
   */
  public ReviewLearningService.RecordOutcome rememberConvention(
      RepoScope scope,
      String owner,
      String repo,
      int prNumber,
      long commentId,
      String author,
      String text) {
    return store.save(
        new ReviewLearningService.LearningInput(
            scope,
            owner + "/" + repo,
            ReviewLearning.KIND_CONVENTION,
            null,
            null,
            null,
            text,
            prNumber,
            pullRequestUrl(owner, repo, prNumber) + "#issuecomment-" + commentId,
            author),
        settings.maxPerRepo());
  }

  /** Active learnings of a repository, newest first, for {@code /learnings}. */
  public List<ReviewLearningService.LearningView> list(RepoScope scope) {
    return store.listActive(scope, settings.maxPerRepo());
  }

  /** Retracts one learning of this repository, for {@code /forget}. */
  public ReviewLearningService.RetractOutcome forget(RepoScope scope, long id, String login) {
    return store.retract(scope, id, login);
  }
}
