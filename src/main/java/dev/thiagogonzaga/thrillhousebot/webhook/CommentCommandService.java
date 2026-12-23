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
package dev.thiagogonzaga.thrillhousebot.webhook;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ReviewExecutor;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLException;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.review.BrandChrome;
import dev.thiagogonzaga.thrillhousebot.review.ChangelogEntryGenerator;
import dev.thiagogonzaga.thrillhousebot.review.DocGenerationService;
import dev.thiagogonzaga.thrillhousebot.review.MarkdownSafe;
import dev.thiagogonzaga.thrillhousebot.review.OutdatedOutputHider;
import dev.thiagogonzaga.thrillhousebot.review.PrDescriptionGenerator;
import dev.thiagogonzaga.thrillhousebot.review.PrImprovementService;
import dev.thiagogonzaga.thrillhousebot.review.ReviewContextLoader;
import dev.thiagogonzaga.thrillhousebot.review.ReviewDispatcher;
import dev.thiagogonzaga.thrillhousebot.review.ReviewOrchestrator;
import dev.thiagogonzaga.thrillhousebot.review.ReviewSkipReason;
import dev.thiagogonzaga.thrillhousebot.review.SuggestionFormatter;
import dev.thiagogonzaga.thrillhousebot.review.UnitTestGenerator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Executes the comment commands beyond {@code /review} — {@code /help}, {@code /summary}, {@code
 * /describe}, {@code /changelog}, {@code /add-docs}, {@code /improve}, {@code /generate-tests},
 * {@code /resolve}, {@code /pause}, {@code /resume}, {@code /learnings}, {@code /forget}, {@code
 * /remember}. Work runs on the shared review executor so the webhook 200-ack thread is never
 * blocked by GitHub API calls.
 *
 * <p>A command that reaches here was acknowledged with a 👀 reaction, so a path that ends without
 * posting reads on the PR as a hang. The rule these handlers follow is therefore: an acknowledged
 * command produces exactly one visible reply — the requested output, or a one-line notice saying
 * why there is none (paused, switched off, already satisfied, nothing to say). A command from
 * someone without write access gets neither: {@code WebhookEvents} checks the commenter before the
 * reaction and drops the command, since replying would let any commenter make the bot post, and the
 * handlers check again before doing anything. {@code /help} is open to anyone; for a commenter
 * without write access {@code WebhookEvents} lets it through once per pull request in each {@link
 * HelpReplyLimiter} window.
 *
 * <p>{@code /fix} reaches here only as a PR-level comment, where it cannot name a finding and gets
 * a usage pointer; the finding-thread form goes from the webhook entry straight to {@code
 * FixService}.
 */
@ApplicationScoped
public class CommentCommandService {

  private static final Logger log = LoggerFactory.getLogger(CommentCommandService.class);

  private static final String ACCEPT = "application/vnd.github+json";

  /** Posted when a review-generating command lands on a paused PR. */
  static String pausedNotice(String botName) {
    return OutdatedOutputHider.pauseOpening(botName)
        + "paused on this PR. Comment `/resume` to re-enable reviews.";
  }

  /** Posted when {@code /review} lands on a closed or merged PR (#1458). */
  static final String CLOSED_NOTICE =
      "🔒 This pull request is closed or merged, so `/review` did nothing. "
          + "Reopen it and comment `/review` again to get a review.";

  /** What the operator has to do before {@code /resolve} can work, as the end of a notice. */
  private static final String RESOLVE_GRANT_HINT =
      " Whoever runs the bot needs to grant it "
          + ReviewThreadService.RESOLVE_PERMISSION
          + " and accept the change on the installation.";

  /** Posted when GitHub refuses {@code /resolve} because the App lacks the permission (#1471). */
  static final String RESOLVE_NOT_PERMITTED_NOTICE =
      "⚠️ GitHub does not let this App resolve review threads, so they stay open."
          + RESOLVE_GRANT_HINT;

  /** Posted when {@code /resolve} could not read the pull request's review threads (#1471). */
  static final String RESOLVE_LISTING_FAILED_NOTICE =
      "⚠️ GitHub did not return this pull request's review threads, so none was resolved. The bot's"
          + " log has GitHub's reason; comment `/resolve` again to retry.";

  /**
   * Posted when {@code /summary} declines because the PR already carries a bot summary. The command
   * only regenerates a summary that is missing, so the way to get a fresh one is to delete the
   * existing comment first.
   */
  static String summaryAlreadyPresent(String botName) {
    return OutdatedOutputHider.summaryPresentOpening(botName)
        + ", so `/summary` did nothing. Delete that summary comment and comment `/summary` again to"
        + " regenerate it.";
  }

  private static final String HELP_BODY_TEMPLATE =
      """
      | Command | What it does |
      |---------|--------------|
      | `/review` | Run a fresh review of this PR |
      | `/summary` | Post the PR summary if it isn't already on the PR (regenerates a deleted one) |
      | `/describe` | Suggest an improved PR title and description from the diff |
      | `/changelog` | Draft a CHANGELOG entry for this PR from the diff |
      | `/add-docs` | Suggest docstrings for the symbols changed in this PR |
      | `/improve` | Suggest committable improvements across the whole PR |
      | `/generate-tests` | Suggest unit tests for the code changed in this PR |
      | `/fix` | On a finding thread: open a PR with a proposed fix for that finding (opt-in) |
      | `/resolve` | Resolve {botName}'s open finding threads on this PR |
      | `/pause` | Silence the bot on this PR (no automatic or manual reviews) |
      | `/resume` | Re-enable the bot on a paused PR |
      | `/learnings` | List what the bot remembers about this repository (when learnings are on) |
      | `/remember <text>` | Remember a convention for later reviews of this repository |
      | `/forget <id>` | Retract one remembered learning |
      | `/help` | Show this list |

      You can also use the mention form, e.g. `@{botMention} review`. \
      Every command except `/help` requires write access to the repository.""";

  private final ExecutorService executor;
  private final GitHubAuthClient authClient;
  private final GitHubCommentClient commentClient;
  private final GitHubReviewClient reviewClient;
  private final ReviewThreadService reviewThreadService;
  private final ReviewDispatcher reviewDispatcher;
  private final ReviewContextLoader contextLoader;
  private final PrPauseService prPauseService;
  private final ManualReviewAuthorizer authorizer;
  private final TriggerDetector triggerDetector;
  private final PrDescriptionGenerator descriptionGenerator;
  private final ChangelogEntryGenerator changelogGenerator;
  private final DocGenerationService docGenerationService;
  private final PrImprovementService improvementService;
  private final UnitTestGenerator testGenerator;
  private final ThrillhouseConfig config;
  private final LearningCommands learningCommands;
  private final BotIdentity botIdentity;

  @Inject
  public CommentCommandService(
      @ReviewExecutor ExecutorService executor,
      GitHubAuthClient authClient,
      @RestClient GitHubCommentClient commentClient,
      @RestClient GitHubReviewClient reviewClient,
      ReviewThreadService reviewThreadService,
      ReviewDispatcher reviewDispatcher,
      ReviewContextLoader contextLoader,
      PrPauseService prPauseService,
      ManualReviewAuthorizer authorizer,
      TriggerDetector triggerDetector,
      PrDescriptionGenerator descriptionGenerator,
      ChangelogEntryGenerator changelogGenerator,
      DocGenerationService docGenerationService,
      PrImprovementService improvementService,
      UnitTestGenerator testGenerator,
      ThrillhouseConfig config,
      LearningCommands learningCommands,
      BotIdentity botIdentity) {
    this.executor = executor;
    this.authClient = authClient;
    this.commentClient = commentClient;
    this.reviewClient = reviewClient;
    this.reviewThreadService = reviewThreadService;
    this.reviewDispatcher = reviewDispatcher;
    this.contextLoader = contextLoader;
    this.prPauseService = prPauseService;
    this.authorizer = authorizer;
    this.triggerDetector = triggerDetector;
    this.descriptionGenerator = descriptionGenerator;
    this.changelogGenerator = changelogGenerator;
    this.docGenerationService = docGenerationService;
    this.improvementService = improvementService;
    this.testGenerator = testGenerator;
    this.config = config;
    this.learningCommands = learningCommands;
    this.botIdentity = botIdentity;
  }

  /**
   * PR coordinates and commenter identity for one command, plus the comment itself: its id (for a
   * source link) and body (for a command that takes an argument, such as {@code /forget 12}).
   */
  public record CommandContext(
      CommentCommand command,
      String owner,
      String repo,
      int prNumber,
      String defaultBranch,
      long installationId,
      long repositoryId,
      String login,
      String authorAssociation,
      long commentId,
      String body) {

    /** The installation and repository the command's PR belongs to. */
    public RepoScope scope() {
      return new RepoScope(installationId, repositoryId);
    }

    /** A context for a command that reads no argument and cites no comment. */
    public CommandContext(
        CommentCommand command,
        String owner,
        String repo,
        int prNumber,
        String defaultBranch,
        long installationId,
        long repositoryId,
        String login,
        String authorAssociation) {
      this(
          command,
          owner,
          repo,
          prNumber,
          defaultBranch,
          installationId,
          repositoryId,
          login,
          authorAssociation,
          0L,
          "");
    }
  }

  /** Runs the command's effect asynchronously. */
  public void handle(CommandContext ctx) {
    executor.execute(() -> execute(ctx));
  }

  /** Posts the paused notice asynchronously — used when a {@code /review} lands on a paused PR. */
  public void notifyPaused(CommandContext ctx) {
    postNotice(ctx, pausedNotice(botName()), "paused");
  }

  /**
   * Posts the closed notice asynchronously — used when a {@code /review} lands on a closed or
   * merged PR (#1458).
   */
  public void notifyClosed(CommandContext ctx) {
    postNotice(ctx, CLOSED_NOTICE, "closed");
  }

  private void postNotice(CommandContext ctx, String notice, String kind) {
    executor.execute(
        () -> {
          try {
            postComment(authClient.getAuthHeader(ctx.installationId(), ctx.repo()), ctx, notice);
          } catch (RuntimeException e) {
            log.warn(
                "Failed to post {} notice on {}/{} #{}",
                kind,
                ctx.owner(),
                ctx.repo(),
                num(ctx),
                e);
          }
        });
  }

  /** Visible for tests: performs the command effect on the calling thread. */
  void execute(CommandContext ctx) {
    try {
      var auth = authClient.getAuthHeader(ctx.installationId(), ctx.repo());
      switch (ctx.command()) {
        case HELP -> postComment(auth, ctx, helpText());
        case SUMMARY -> handleSummary(ctx, auth);
        case DESCRIBE -> handleDescribe(ctx, auth);
        case CHANGELOG -> handleChangelog(ctx, auth);
        case ADD_DOCS -> handleAddDocs(ctx, auth);
        case IMPROVE -> handleImprove(ctx, auth);
        case GENERATE_TESTS -> handleGenerateTests(ctx, auth);
        case FIX -> handleFix(ctx, auth);
        case RESOLVE -> handleResolve(ctx, auth);
        case PAUSE -> handlePause(ctx, auth);
        case RESUME -> handleResume(ctx, auth);
        case LEARNINGS, FORGET, REMEMBER -> handleLearnings(ctx, auth);
        default -> log.debug("CommentCommandService ignoring command {}", ctx.command());
      }
    } catch (RuntimeException e) {
      log.error(
          "Failed to handle {} command on {}/{} #{}",
          ctx.command(),
          ctx.owner(),
          ctx.repo(),
          num(ctx),
          e);
    }
  }

  String helpText() {
    return helpText(BrandChrome.from(config), botIdentity);
  }

  static String helpText(BrandChrome chrome, BotIdentity identity) {
    var effectiveIdentity = identity != null ? identity : BotIdentity.from(null);
    var safeName = BrandChrome.proseName(effectiveIdentity);
    var safeMention = MarkdownSafe.inlineCode(effectiveIdentity.primaryMention());
    var sb =
        new StringBuilder(chrome.botHeading(2, effectiveIdentity, "commands"))
            .append("\n\n")
            .append(
                HELP_BODY_TEMPLATE
                    .replace("{botName}", safeName)
                    .replace("{botMention}", safeMention));
    if (chrome.siteLinksEnabled()) {
      sb.append("\n\n").append(chrome.summaryFooter(effectiveIdentity, List.of()));
    }
    return sb.toString();
  }

  private void handleSummary(CommandContext ctx, String auth) {
    if (!authorized(ctx)) {
      log.info("Ignoring unauthorized /summary from @{} on PR #{}", ctx.login(), num(ctx));
      return;
    }
    if (prPauseService.isPaused(ctx.scope(), ctx.owner(), ctx.repo(), ctx.prNumber())) {
      postComment(auth, ctx, pausedNotice(botName()));
      return;
    }
    if (contextLoader.botSummaryCommentExists(auth, ctx.owner(), ctx.repo(), ctx.prNumber())) {
      log.info(
          "Declining /summary — a summary comment is already present on {}/{} #{}",
          ctx.owner(),
          ctx.repo(),
          num(ctx));
      postComment(auth, ctx, summaryAlreadyPresent(botName()));
      return;
    }
    log.info(
        "Generating summary via review for {}/{} #{} (triggered by @{})",
        ctx.owner(),
        ctx.repo(),
        num(ctx),
        ctx.login());
    reviewDispatcher.dispatch(
        ReviewOrchestrator.ReviewRequest.builder(ctx.owner(), ctx.repo(), ctx.prNumber())
            .prTitle("(manual summary)")
            .prDescription("")
            .defaultBranch(ctx.defaultBranch())
            .installationId(ctx.installationId())
            .repositoryId(ctx.repositoryId())
            .manualTrigger(true)
            .forceSummary(true)
            .build());
  }

  private void handleDescribe(CommandContext ctx, String auth) {
    if (!authorized(ctx)) {
      log.info("Ignoring unauthorized /describe from @{} on PR #{}", ctx.login(), num(ctx));
      return;
    }
    if (prPauseService.isPaused(ctx.scope(), ctx.owner(), ctx.repo(), ctx.prNumber())) {
      postComment(auth, ctx, pausedNotice(botName()));
      return;
    }
    log.info(
        "Generating title/description suggestion for {}/{} #{} (triggered by @{})",
        ctx.owner(),
        ctx.repo(),
        num(ctx),
        ctx.login());
    var suggestion =
        descriptionGenerator.generate(
            ctx.owner(),
            ctx.repo(),
            ctx.prNumber(),
            ctx.defaultBranch(),
            ctx.installationId(),
            auth);
    postComment(auth, ctx, suggestion != null ? suggestion : noOutputNotice("/describe"));
  }

  private void handleChangelog(CommandContext ctx, String auth) {
    if (!authorized(ctx)) {
      log.info("Ignoring unauthorized /changelog from @{} on PR #{}", ctx.login(), num(ctx));
      return;
    }
    if (prPauseService.isPaused(ctx.scope(), ctx.owner(), ctx.repo(), ctx.prNumber())) {
      postComment(auth, ctx, pausedNotice(botName()));
      return;
    }
    log.info(
        "Drafting changelog entry for {}/{} #{} (triggered by @{})",
        ctx.owner(),
        ctx.repo(),
        num(ctx),
        ctx.login());
    var entry =
        changelogGenerator.generate(
            ctx.owner(),
            ctx.repo(),
            ctx.prNumber(),
            ctx.defaultBranch(),
            ctx.installationId(),
            auth);
    postComment(auth, ctx, entry != null ? entry : noOutputNotice("/changelog"));
  }

  private void handleAddDocs(CommandContext ctx, String auth) {
    if (!authorized(ctx)) {
      log.info("Ignoring unauthorized /add-docs from @{} on PR #{}", ctx.login(), num(ctx));
      return;
    }
    if (!config.review().addDocsEnabled()) {
      declineAsDisabled(ctx, auth, "/add-docs", "add-docs-enabled");
      return;
    }
    if (prPauseService.isPaused(ctx.scope(), ctx.owner(), ctx.repo(), ctx.prNumber())) {
      postComment(auth, ctx, pausedNotice(botName()));
      return;
    }
    log.info(
        "Generating docs for {}/{} #{} (triggered by @{})",
        ctx.owner(),
        ctx.repo(),
        num(ctx),
        ctx.login());
    docGenerationService.handle(
        new DocGenerationService.DocTask(
            ctx.owner(), ctx.repo(), ctx.prNumber(), ctx.defaultBranch(), ctx.installationId()));
  }

  private void handleImprove(CommandContext ctx, String auth) {
    if (!authorized(ctx)) {
      log.info("Ignoring unauthorized /improve from @{} on PR #{}", ctx.login(), num(ctx));
      return;
    }
    if (!config.review().improveEnabled()) {
      declineAsDisabled(ctx, auth, "/improve", "improve-enabled");
      return;
    }
    if (prPauseService.isPaused(ctx.scope(), ctx.owner(), ctx.repo(), ctx.prNumber())) {
      postComment(auth, ctx, pausedNotice(botName()));
      return;
    }
    log.info(
        "Generating improvements for {}/{} #{} (triggered by @{})",
        ctx.owner(),
        ctx.repo(),
        num(ctx),
        ctx.login());
    improvementService.handle(
        new PrImprovementService.ImproveTask(
            ctx.owner(), ctx.repo(), ctx.prNumber(), ctx.defaultBranch(), ctx.installationId()),
        auth);
  }

  private void handleGenerateTests(CommandContext ctx, String auth) {
    if (!authorized(ctx)) {
      log.info("Ignoring unauthorized /generate-tests from @{} on PR #{}", ctx.login(), num(ctx));
      return;
    }
    if (!config.review().generateTestsEnabled()) {
      declineAsDisabled(ctx, auth, "/generate-tests", "generate-tests-enabled");
      return;
    }
    if (prPauseService.isPaused(ctx.scope(), ctx.owner(), ctx.repo(), ctx.prNumber())) {
      postComment(auth, ctx, pausedNotice(botName()));
      return;
    }
    log.info(
        "Generating unit tests for {}/{} #{} (triggered by @{})",
        ctx.owner(),
        ctx.repo(),
        num(ctx),
        ctx.login());
    var suggestion =
        testGenerator.generate(
            ctx.owner(),
            ctx.repo(),
            ctx.prNumber(),
            ctx.defaultBranch(),
            ctx.installationId(),
            ctx.repositoryId(),
            auth);
    postComment(auth, ctx, suggestion != null ? suggestion : noOutputNotice("/generate-tests"));
  }

  /** Posted when {@code /fix} is used as a PR-level comment instead of on a finding thread. */
  static String fixUsage(String botName) {
    return "🔧 `/fix` works on a specific finding: reply `/fix` directly on "
        + BrandChrome.withArticle(botName)
        + " finding thread (an inline review comment) and "
        + botName
        + " will draft the change on a bot branch and open a PR targeting this PR's branch.";
  }

  /**
   * A {@code /fix} typed as a PR-level comment cannot name a finding, so it gets a usage pointer
   * instead of a fix; a paused pull request gets the paused notice instead, as for the other
   * commands. The review-thread form is routed directly to {@code FixService} by the webhook entry
   * and never reaches here.
   */
  private void handleFix(CommandContext ctx, String auth) {
    if (!authorized(ctx)) {
      log.info("Ignoring unauthorized /fix from @{} on PR #{}", ctx.login(), num(ctx));
      return;
    }
    if (prPauseService.isPaused(ctx.scope(), ctx.owner(), ctx.repo(), ctx.prNumber())) {
      postComment(auth, ctx, pausedNotice(botName()));
      return;
    }
    if (!config.review().fix().enabled()) {
      declineAsDisabled(ctx, auth, "/fix", "fix.enabled");
      return;
    }
    postComment(auth, ctx, fixUsage(botName()));
  }

  private void handleResolve(CommandContext ctx, String auth) {
    if (!authorized(ctx)) {
      log.info("Ignoring unauthorized /resolve from @{} on PR #{}", ctx.login(), num(ctx));
      return;
    }
    var botRoots = botRootComments(auth, ctx);
    if (botRoots.isEmpty()) {
      postComment(auth, ctx, OutdatedOutputHider.nothingToResolveNotice(botName()));
      return;
    }
    Map<Long, ReviewThreadService.ThreadRef> threads;
    try {
      threads =
          reviewThreadService.threadsByRootComment(auth, ctx.owner(), ctx.repo(), ctx.prNumber());
    } catch (RuntimeException e) {
      log.warn("Failed to list the review threads of {} #{}", repository(ctx), num(ctx), e);
      postComment(
          auth,
          ctx,
          notPermitted(e) ? RESOLVE_NOT_PERMITTED_NOTICE : RESOLVE_LISTING_FAILED_NOTICE);
      return;
    }
    postComment(auth, ctx, resolveThreads(ctx, auth, botRoots, threads));
  }

  /**
   * Resolves each open bot thread and returns the reply for what happened to them. This closes no
   * finding: the command names none and gives no reason, and the code may still hold every defect,
   * so each finding's stored row stays open and the next review counts and checks it (#1437).
   */
  private String resolveThreads(
      CommandContext ctx,
      String auth,
      List<GitHubReviewClient.PullRequestComment> botRoots,
      Map<Long, ReviewThreadService.ThreadRef> threads) {
    var resolved = 0;
    var failed = 0;
    for (var root : botRoots) {
      var thread = threads.get(root.id());
      if (thread == null || thread.resolved()) {
        continue;
      }
      try {
        if (reviewThreadService.resolve(auth, thread.id())) {
          resolved++;
          logResolved(ctx, thread, root);
        } else {
          failed++;
        }
      } catch (RuntimeException e) {
        log.warn(
            "Failed to resolve thread {} on {} #{}", thread.id(), repository(ctx), num(ctx), e);
        if (notPermitted(e)) {
          return resolveRefused(resolved, botName());
        }
        failed++;
      }
    }
    return resolveOutcome(resolved, failed, botName());
  }

  /** Names a thread {@code /resolve} closed by its finding's key, never by the finding's text. */
  private static void logResolved(
      CommandContext ctx,
      ReviewThreadService.ThreadRef thread,
      GitHubReviewClient.PullRequestComment root) {
    if (log.isInfoEnabled()) {
      log.info(
          "Resolved thread {} on {} #{} for /resolve; its finding stays open until a review"
              + " closes it: finding key {}",
          thread.id(),
          repository(ctx),
          num(ctx),
          SuggestionFormatter.parseFindingKey(root.body()).orElse("not marked"));
    }
  }

  private static boolean notPermitted(RuntimeException e) {
    return e instanceof GitHubGraphQLException refusal && refusal.isNotPermitted();
  }

  /**
   * What {@code /resolve} answers when GitHub refuses a thread for want of the permission: the
   * notice alone when nothing was resolved, and otherwise the threads resolved before the refusal
   * as well, so the reply never says they all stay open when some were closed.
   */
  private static String resolveRefused(int resolved, String botName) {
    return resolved == 0
        ? RESOLVE_NOT_PERMITTED_NOTICE
        : OutdatedOutputHider.RESOLVED_OPENING
            + resolved
            + OutdatedOutputHider.findingThreads(botName)
            + ". ⚠️ GitHub then refused to let this App resolve"
            + " review threads, so the rest stay open."
            + RESOLVE_GRANT_HINT;
  }

  /**
   * What {@code /resolve} answers: the threads it resolved, and the ones it tried and GitHub left
   * open, so a run where every attempt failed never reads as nothing to resolve (#1471).
   */
  private static String resolveOutcome(int resolved, int failed, String botName) {
    if (failed == 0) {
      return resolved > 0
          ? OutdatedOutputHider.RESOLVED_OPENING
              + resolved
              + OutdatedOutputHider.findingThreads(botName)
              + "."
          : OutdatedOutputHider.nothingToResolveNotice(botName);
    }
    var leftOpen = " could not be resolved and stay(s) open; the bot's log has GitHub's reason.";
    return resolved > 0
        ? OutdatedOutputHider.RESOLVED_OPENING
            + resolved
            + OutdatedOutputHider.findingThreads(botName)
            + ". ⚠️ "
            + failed
            + " more"
            + leftOpen
        : OutdatedOutputHider.LEFT_OPEN_OPENING
            + failed
            + OutdatedOutputHider.findingThreads(botName)
            + leftOpen;
  }

  private void handlePause(CommandContext ctx, String auth) {
    if (!authorized(ctx)) {
      log.info("Ignoring unauthorized /pause from @{} on PR #{}", ctx.login(), num(ctx));
      return;
    }
    if (!pauseIfPossible(ctx)) {
      return;
    }
    ruleOutHeldReview(ctx);
    postComment(
        auth,
        ctx,
        OutdatedOutputHider.pauseOpening(botName())
            + "now paused on this PR — automatic and manual reviews are silenced. "
            + "Comment `/resume` to re-enable.");
  }

  /**
   * Rules out the review a limit held back and that has not started: it is not to run on a paused
   * pull request. Best-effort: the pull request is paused either way, and the next event for it
   * rules the review out through the paused branch, so a failure here is logged and the pause is
   * still confirmed.
   */
  private void ruleOutHeldReview(CommandContext ctx) {
    try {
      reviewDispatcher.ruleOut(
          ctx.scope(),
          ctx.prNumber(),
          ReviewSkipReason.PAUSED,
          "PR was paused via /pause before the review a limit held back for it started");
    } catch (RuntimeException e) {
      log.warn(
          "Could not rule out the held review of PR #{} on /pause; the next event for it will",
          num(ctx),
          e);
    }
  }

  /**
   * Pauses the PR, tolerating a concurrent {@code /pause} that wins the insert race. The unique
   * constraint lets only one of two simultaneous inserts succeed; the loser's transaction throws,
   * but the PR is paused either way — so a row that exists afterwards counts as success.
   *
   * @return whether the PR is paused after this call (newly, or by a concurrent {@code /pause})
   */
  private boolean pauseIfPossible(CommandContext ctx) {
    try {
      prPauseService.pause(ctx.scope(), ctx.owner(), ctx.repo(), ctx.prNumber());
      return true;
    } catch (RuntimeException e) {
      boolean paused =
          prPauseService.isPaused(ctx.scope(), ctx.owner(), ctx.repo(), ctx.prNumber());
      if (paused) {
        log.debug("Concurrent /pause already paused {}/{} #{}", ctx.owner(), ctx.repo(), num(ctx));
      } else {
        log.error("Failed to pause {}/{} #{}", ctx.owner(), ctx.repo(), num(ctx), e);
      }
      return paused;
    }
  }

  private void handleResume(CommandContext ctx, String auth) {
    if (!authorized(ctx)) {
      log.info("Ignoring unauthorized /resume from @{} on PR #{}", ctx.login(), num(ctx));
      return;
    }
    var wasPaused = prPauseService.resume(ctx.scope(), ctx.owner(), ctx.repo(), ctx.prNumber());
    postComment(
        auth,
        ctx,
        wasPaused
            ? OutdatedOutputHider.resumedNotice(botName())
                + " Comment `/review` to run a review now."
            : OutdatedOutputHider.notPausedNotice(botName()));
  }

  /**
   * {@code /learnings}, {@code /forget <id>} and {@code /remember <text>} (#38). Write access is
   * required for all three — listing too, for the same reason every other command requires it: a
   * reply to anyone would let any commenter make the bot post — and a deployment with the store off
   * says so, naming the switch.
   */
  private void handleLearnings(CommandContext ctx, String auth) {
    var command = "/" + ctx.command().name().toLowerCase(Locale.ROOT);
    if (!authorized(ctx)) {
      log.info("Ignoring unauthorized {} from @{} on PR #{}", command, ctx.login(), num(ctx));
      return;
    }
    if (!learningCommands.enabled()) {
      declineAsDisabled(ctx, auth, command, "learnings.enabled");
      return;
    }
    postComment(auth, ctx, learningCommands.reply(ctx));
  }

  /**
   * The bot's own inline finding comments, each the root of its thread (a root carries no reply
   * id). Walks every page so a PR with many comments does not leave later-page bot threads
   * unresolved.
   */
  private List<GitHubReviewClient.PullRequestComment> botRootComments(
      String auth, CommandContext ctx) {
    return reviewClient
        .listPullRequestComments(auth, ACCEPT, ctx.owner(), ctx.repo(), ctx.prNumber())
        .stream()
        .filter(
            c ->
                c.inReplyToId() == null
                    && c.user() != null
                    && triggerDetector.isBotComment(c.user().login()))
        .toList();
  }

  /**
   * Logs and answers a command that is switched off for this deployment, naming the config key an
   * administrator would flip. The kill-switch check sits after the authorization check in every
   * handler precisely so this reply exists: a notice posted before authorization would let any
   * commenter make the bot speak on a repository whose maintainers turned the command off.
   */
  private void declineAsDisabled(
      CommandContext ctx, String auth, String command, String configKey) {
    log.info("Declining {} on PR #{} — the command is disabled", command, num(ctx));
    postComment(
        auth,
        ctx,
        OutdatedOutputHider.DISABLED_OPENING
            + command
            + "` is disabled on this "
            + botName()
            + " deployment. An administrator can turn it back on with `thrillhousebot.review."
            + configKey
            + "=true`.");
  }

  /**
   * The reply for a generator that produced nothing to post. The two causes are indistinguishable
   * from here — the generators return {@code null} both when the PR gave them nothing worth saying
   * and when every batch call failed — so the notice names both rather than assert a verdict the
   * caller cannot support.
   */
  private String noOutputNotice(String command) {
    return OutdatedOutputHider.noOutputOpening(botName())
        + command
        + "` output to post for this PR — it found nothing to suggest, or the generation did not"
        + " complete. Re-run `"
        + command
        + "` to try again.";
  }

  /** The bot's name as the replies write it. */
  private String botName() {
    return BrandChrome.proseName(botIdentity);
  }

  private boolean authorized(CommandContext ctx) {
    return authorizer.isAuthorized(
        ctx.owner(), ctx.repo(), ctx.installationId(), ctx.login(), ctx.authorAssociation());
  }

  private void postComment(String auth, CommandContext ctx, String body) {
    commentClient.createComment(
        auth,
        ACCEPT,
        ctx.owner(),
        ctx.repo(),
        ctx.prNumber(),
        new GitHubCommentClient.CreateCommentRequest(body));
  }

  private static String repository(CommandContext ctx) {
    return ctx.owner() + "/" + ctx.repo();
  }

  private static int num(CommandContext ctx) {
    return ctx.prNumber();
  }
}
