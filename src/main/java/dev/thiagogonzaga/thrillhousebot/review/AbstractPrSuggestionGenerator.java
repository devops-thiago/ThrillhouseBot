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

import dev.langchain4j.service.Result;
import dev.thiagogonzaga.thrillhousebot.config.ActiveModelSettings;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettingsResolver;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiResponseTruncatedException;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiResponses;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReasoningRepeat;
import dev.thiagogonzaga.thrillhousebot.review.ai.ResponseCaps;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import io.quarkus.logging.Log;
import java.util.List;
import java.util.function.Supplier;

/**
 * Shared loading <em>and batch planning</em> for the on-request "suggestion from the diff" commands
 * ({@code /describe}, {@code /changelog}, {@code /improve}). They all load the same inputs — the
 * PR's reviewable files, its current title/body, and the resolved repository instructions — before
 * handing them to their own assistant, so that fetch-and-degrade logic lives here once. Every fetch
 * fails soft: a failure degrades to empty context (or, for the file list, to {@code null} so the
 * caller posts nothing) rather than a noisy error on the PR.
 *
 * <p>Coverage is planned the way the review path has planned it since #53: {@link
 * #planBatches(List, Inputs, String, String, int)} splits the <em>file list</em> into
 * token-budgeted batches so every changed file reaches some model call, and the files that did not
 * are named in {@link #disclosure(DiffBudgetPlanner.BudgetPlan)}. That replaces {@code
 * max-diff-lines}, which used to shrink a large PR to its first N lines before the model ever saw
 * it — a second, cruder ceiling in front of the token budget, and one that dropped whole files
 * silently.
 *
 * <p>Batching is only the map step. Each command reduces its per-batch results itself, because the
 * reductions genuinely differ (a union of suggestions, a synthesized description, one merged
 * changelog entry). A command whose reduce costs an extra model call reserves it here, via the
 * {@code reservedCalls} argument, exactly as the review path reserves one for its summary.
 *
 * <p>A command's calls are one run in {@link ReviewTokenLedger} ({@link #openRun}), so a call that
 * spent its whole cap reasoning is repeated once, as on the review path, unless the run's spend has
 * reached the per-review ceiling (#1175).
 */
public abstract class AbstractPrSuggestionGenerator {

  /** The ledger key of the command run this thread is in, set by {@link #openRun}. */
  private static final ThreadLocal<Long> RUN_KEY = new ThreadLocal<>();

  /**
   * The PR context a suggestion is generated from. {@code headSha} and {@code reviewableFiles} are
   * the head commit and the ignore-filtered files behind the diff — carried here (rather than
   * re-fetched) for the commands that anchor their suggestions back onto the diff.
   *
   * <p>There is deliberately no whole-PR diff render here. Since #457 every command sends {@link
   * DiffBudgetPlanner.DiffBatch#text()}, rendered per batch from {@code reviewableFiles}, and the
   * whole-PR render survived only as the "is there anything to work from" signal — a {@code
   * max-diff-lines}-capped string, hundreds of kilobytes on a large PR, built on every call and
   * read once for {@code isBlank()} (#474). {@code reviewableFiles} answers that question directly,
   * and a field whose meaning had come to depend on which command built it (empty was "abort" here,
   * "normal" for {@code /add-docs}) is better absent than documented.
   */
  protected record Inputs(
      String title,
      String body,
      String instructions,
      String headSha,
      List<GitHubPullRequestClient.FileDiff> reviewableFiles) {
    protected Inputs {
      reviewableFiles = reviewableFiles == null ? List.of() : List.copyOf(reviewableFiles);
    }
  }

  /**
   * The repository a command is running against, as needed to resolve that repository's own
   * settings. The PR number is deliberately absent: nothing resolved from these coordinates is
   * per-PR.
   */
  protected record CommandTarget(
      String owner, String repo, String defaultBranch, long installationId) {}

  private GitHubPullRequestClient prClient;
  private ReviewDiffFormatter diffFormatter;
  private InstructionsResolver instructionsResolver;
  private RepoSettingsResolver repoSettingsResolver;
  private DiffBudgetPlanner budgetPlanner;
  private ActiveModelSettings activeModel;
  private ThrillhouseConfig config;
  private ReviewTokenLedger tokenLedger;
  private BotIdentity botIdentity;

  /**
   * No-args constructor required so CDI can synthesize the client-proxy subclass for the
   * {@code @ApplicationScoped} concrete generators; the proxy delegates to the real bean and never
   * reads these fields. Not for direct use.
   */
  protected AbstractPrSuggestionGenerator() {}

  /** The collaborators every command generator shares, handed over by its CDI constructor. */
  record Shared(
      GitHubPullRequestClient prClient,
      ReviewDiffFormatter diffFormatter,
      InstructionsResolver instructionsResolver,
      RepoSettingsResolver repoSettingsResolver,
      DiffBudgetPlanner budgetPlanner,
      ActiveModelSettings activeModel,
      ThrillhouseConfig config,
      ReviewTokenLedger tokenLedger) {}

  protected AbstractPrSuggestionGenerator(Shared shared, BotIdentity botIdentity) {
    this.prClient = shared.prClient();
    this.diffFormatter = shared.diffFormatter();
    this.instructionsResolver = shared.instructionsResolver();
    this.repoSettingsResolver = shared.repoSettingsResolver();
    this.budgetPlanner = shared.budgetPlanner();
    this.activeModel = shared.activeModel();
    this.config = shared.config();
    this.tokenLedger = shared.tokenLedger();
    this.botIdentity = botIdentity;
  }

  /**
   * Opens the ledger run for one command: every {@link #callAssistant} on this thread until the
   * returned run is closed meters into it, so the spend ceiling counts the command's calls together
   * as it counts a review's.
   */
  protected Run openRun() {
    return new Run(tokenLedger, tokenLedger.openRun());
  }

  /** One command's ledger run; closing it drops the entry. */
  protected static final class Run implements AutoCloseable {

    private final ReviewTokenLedger ledger;
    private final long key;

    private Run(ReviewTokenLedger ledger, long key) {
      this.ledger = ledger;
      this.key = key;
      RUN_KEY.set(key);
    }

    @Override
    public void close() {
      RUN_KEY.remove();
      ledger.clear(key);
    }
  }

  /**
   * Loads the reviewable files, current title/body, and resolved instructions for a PR, or {@code
   * null} when there is nothing to work from (so the caller posts nothing). {@code command} labels
   * the operation in logs (e.g. {@code "/describe"}).
   *
   * <p>"Nothing to work from" is an empty reviewable-file list: the files could not be fetched, the
   * PR changes none, every changed file is ignored or a pure rename, or the content of every other
   * one is withheld by configuration (#1959). The ignored case used to pass this check — the
   * whole-PR render it read is non-blank whenever the raw list is — and reach the same outcome one
   * step later, from an empty batch plan, after loading a title, body and instructions for a call
   * that was never going to be made (#474).
   */
  protected Inputs loadInputs(
      String owner,
      String repo,
      int prNumber,
      String defaultBranch,
      long installationId,
      String auth,
      String command) {
    var target = new CommandTarget(owner, repo, defaultBranch, installationId);
    var withheld = withheld(target, command);
    var files = SoftLoaders.files(prClient, auth, target, prNumber, command, withheld);
    var reviewable = diffFormatter.reviewableFiles(files);
    if (reviewable == null || nothingToRead(reviewable)) {
      Log.debugf(
          "No reviewable file for %s on %s/%s #%d — posting nothing",
          command, owner, repo, prNumber);
      return null;
    }
    var details = SoftLoaders.pullRequest(prClient, auth, owner, repo, prNumber, command);
    String title = details != null && details.title() != null ? details.title() : "";
    String body = details != null && details.body() != null ? details.body() : "";
    String headSha = details != null && details.head() != null ? details.head().sha() : null;
    String instructions =
        withheld
            .instructions(
                SoftLoaders.instructions(
                    instructionsResolver, owner, repo, defaultBranch, installationId, command))
            .content();
    return new Inputs(title, body, instructions, headSha, reviewable);
  }

  /**
   * The files whose content is never sent to the model for {@code target}'s repository (#1959). A
   * command screens its changed files with it where it loads them, and passes the instructions and
   * the project stack it reads through it.
   */
  protected WithheldFiles.Globs withheld(CommandTarget target, String command) {
    return SoftLoaders.withheld(diffFormatter, repoSettingsResolver, target, command);
  }

  /**
   * Whether {@code reviewable} gives a command nothing to work from: no file, or only files whose
   * content is withheld, of which a call would get the names alone.
   */
  protected static boolean nothingToRead(List<GitHubPullRequestClient.FileDiff> reviewable) {
    return reviewable.stream().allMatch(GitHubPullRequestClient.FileDiff::withheld);
  }

  /**
   * Re-filters the loaded file list through the repository's own ignore patterns (#449) on top of
   * the deployment-wide ones {@link #loadInputs} already applied. Per-repo patterns are strictly
   * additive, so narrowing the already-global-filtered list yields exactly the effective set
   * without re-fetching the diff. Fails soft to the global set, like the review path.
   *
   * <p>This matters more now than it did before batching: while a pass was capped at {@code
   * max-diff-lines}, a repo-ignored file beyond the cap was excluded by accident. Now that every
   * file is in scope it has to be excluded on purpose. <strong>The returned list is authoritative
   * for everything downstream</strong> — batches <em>and</em> any line map built for anchoring. A
   * command that plans batches from the filtered list but resolves lines from the unfiltered one
   * can still land a committable suggestion on a file the repository asked the bot to leave alone.
   */
  protected List<GitHubPullRequestClient.FileDiff> respectPerRepoIgnores(
      CommandTarget target,
      String command,
      List<GitHubPullRequestClient.FileDiff> globallyFiltered) {
    var repoSettings =
        SoftLoaders.repoSettings(
            repoSettingsResolver,
            target.owner(),
            target.repo(),
            target.defaultBranch(),
            target.installationId(),
            command);
    if (repoSettings.ignoredFiles().isEmpty()) {
      return globallyFiltered;
    }
    return diffFormatter.reviewableFiles(
        globallyFiltered, diffFormatter.ignoreGlobs(repoSettings.ignoredFiles()));
  }

  /**
   * Plans a command's pass as token-budgeted batches over the reviewable files, the way the review
   * path does since #53 — rather than one call over a line-capped diff string, which silently drops
   * whole files from commands whose entire value is covering the change set.
   *
   * <p>{@code systemPrompt} and {@code userPrompt} must be the calling command's <em>own</em>
   * prompt constants: they size the fixed overhead every batch call repeats, and sizing a batch
   * against another command's prompts would let an "in-budget" batch overshoot the real input
   * limit. {@code reservedCalls} is how many of the {@code max-ai-calls} allowance the command's
   * reduce step needs (0 when it reduces locally, 1 when it makes a synthesis call).
   *
   * <p>An explicit {@code max-input-tokens <= 0} disables budgeting and yields a single uncapped
   * batch.
   */
  protected DiffBudgetPlanner.BudgetPlan planBatches(
      List<GitHubPullRequestClient.FileDiff> reviewable,
      Inputs inputs,
      String systemPrompt,
      String userPrompt,
      int reservedCalls) {
    return planBatches(reviewable, inputs, systemPrompt, userPrompt, "", reservedCalls);
  }

  /**
   * As {@link #planBatches(List, Inputs, String, String, int)}, for a command that repeats a
   * non-diff section the shared overhead does not know about — {@code extraPerCallSections} is that
   * section, already escaped exactly as the command sends it.
   *
   * <p>This exists because {@link #sharedPromptOverhead} can only account for the inputs every
   * command carries. {@code /generate-tests} also sends the resolved project stack on every call,
   * and a project stack is dependency manifests: kilobytes, not a rounding error. Leaving it out of
   * the estimate is precisely the "in-budget batch overshoots the real input limit" failure the
   * overhead exists to prevent, so a command with its own extra section must declare it here rather
   * than rely on the five-argument form.
   */
  protected DiffBudgetPlanner.BudgetPlan planBatches(
      List<GitHubPullRequestClient.FileDiff> reviewable,
      Inputs inputs,
      String systemPrompt,
      String userPrompt,
      String extraPerCallSections,
      int reservedCalls) {
    if (activeModel.maxInputTokens() <= 0) {
      return budgetPlanner.plan(reviewable, 0, 1);
    }
    return budgetPlanner.plan(
        reviewable,
        sharedPromptOverhead(systemPrompt, userPrompt, inputs) + extraPerCallSections,
        budgetPlanner.perCallInputBudget(),
        maxBatches(reservedCalls));
  }

  /**
   * Everything except the diff that every batch call of one command repeats, so the planner can
   * subtract it before sizing batches. Mirrors how {@link DiffBudgetPlanner#plan(List,
   * dev.thiagogonzaga.thrillhousebot.review.ai.PromptInputs)} assembles the review path's overhead:
   * both prompt templates, the per-call fence scaffolding, and each non-diff section — omitting any
   * of them would let "in-budget" batches overshoot the model's real input limit. The scaffolding
   * is the fixed-width stand-in, not a live fence, so the estimate — and the plan built on it — is
   * the same for the same inputs (#604). The repository instructions arrive fenced afresh on every
   * command, so their fence is sized at that width too (#1627).
   */
  protected String sharedPromptOverhead(String systemPrompt, String userPrompt, Inputs inputs) {
    return systemPrompt
        + userPrompt
        + PromptTemplateEscaper.fenceForBudgeting()
        + PromptTemplateEscaper.escape(inputs.title())
        + PromptTemplateEscaper.escape(inputs.body())
        + PromptTemplateEscaper.forBudgeting(PromptTemplateEscaper.escape(inputs.instructions()));
  }

  /**
   * The most batch calls one run may spend: the {@code max-ai-calls} allowance minus whatever the
   * command's reduce step reserves, so an invocation costs at most what one review costs. Always at
   * least one — a command that can make no call at all would be worse than a partial one, and the
   * uncovered files are disclosed by name either way.
   */
  private int maxBatches(int reservedCalls) {
    return Math.max(1, config.review().maxAiCalls() - Math.max(0, reservedCalls));
  }

  /**
   * The partial-coverage disclosure for a run, sourced from the token-budget plan: files that did
   * not fit any batch, files clipped to fit one, and files GitHub returned no patch text for
   * (#628). All are named, so a large PR says which parts of the change set the command did not
   * cover rather than only how many — and coverage is now bounded by {@code max-ai-calls}, never by
   * the diff render's line cap.
   */
  protected static String disclosure(DiffBudgetPlanner.BudgetPlan plan) {
    if (!plan.truncated()) {
      return "";
    }
    return ReviewResult.truncationDisclosure(
        plan.omittedFiles().size() + plan.clippedFiles().size() + plan.patchlessFiles().size(),
        ReviewResult.TruncationDetail.builder()
            .omittedFileNames(plan.omittedFiles())
            .clippedFileNames(plan.clippedFiles())
            .patchlessFileNames(plan.patchlessFiles())
            .build());
  }

  /**
   * Discloses batches whose model call failed, so a partial pass is never presented as complete.
   * {@code missing} names what is absent as a result, in the command's own terms, and carries its
   * own sentence-ending punctuation.
   */
  protected static String batchFailureNote(int failedBatches, String command, String missing) {
    return failedBatches > 0
        ? "\n\n> ⚠️ **Partial pass.** "
            + failedBatches
            + " batch(es) of this PR could not be analyzed, so "
            + missing
            + " Re-run `"
            + command
            + "` to retry them."
        : "";
  }

  /**
   * Runs an assistant call with the shared fail-soft contract: an empty/blank reply, or any {@link
   * RuntimeException}, degrades to {@code null} (post nothing); a usable reply is returned
   * stripped. {@code command} labels the operation in logs (e.g. {@code "/describe"}). Subclasses
   * supply the actual call (and apply any command-specific post-filtering to the result).
   *
   * <p>Every subclass's assistant is bound to the default model ({@code /describe}, {@code
   * /improve}, {@code /changelog}, {@code /generate-tests}, {@code /add-docs}), so a truncation
   * here is capped by the active model's {@code max-output-tokens} — the concise-bound calls
   * (summary, verifier, replies) do not come through this path.
   *
   * <p>A call that stops at the cap with no content goes through {@link
   * ReasoningRepeat#outsideReview} and is repeated once at a lower effort. Outside an {@link
   * #openRun} the call is its own run.
   */
  protected String callAssistant(String command, Supplier<Result<String>> assistantCall) {
    var runKey = RUN_KEY.get();
    if (runKey == null) {
      try (var _ = openRun()) {
        return callAssistant(command, assistantCall);
      }
    }
    try {
      String suggestion =
          AiResponses.textOrThrowOnTruncation(
              ReasoningRepeat.outsideReview(
                  command + " assistant", assistantCall, config, false, tokenLedger, runKey),
              command + " assistant",
              ResponseCaps.activeCap(activeModel));
      if (suggestion == null || suggestion.isBlank()) {
        Log.debugf("%s assistant produced an empty suggestion — posting nothing", command);
        return null;
      }
      return suggestion.strip();
    } catch (AiResponseTruncatedException e) {
      // Distinct from the generic failure below on purpose: "call failed" sends an operator looking
      // for a provider error, when the cause is a cap they set and can raise.
      Log.warnf("%s — posting nothing. %s", command, e.getMessage());
      return null;
    } catch (RuntimeException e) {
      Log.warnf(e, "%s assistant call failed — posting nothing", command);
      return null;
    }
  }

  /** The formatter used to render the diff, so subclasses can reuse it for line resolution. */
  protected ReviewDiffFormatter diffFormatter() {
    return diffFormatter;
  }

  /** The deployment configuration, so subclasses can read their own caps. */
  protected ThrillhouseConfig config() {
    return config;
  }

  /**
   * The install's name for a sentence that names the bot, never a hard-coded product name: {@link
   * BrandChrome#proseName}.
   */
  protected String botDisplayName() {
    return BrandChrome.proseName(botIdentity);
  }

  /** Visual chrome resolved from the current branding configuration. */
  protected BrandChrome brandChrome() {
    return BrandChrome.from(config);
  }

  /** Renders the top-level branded heading for a suggestion comment, ending with a blank line. */
  protected String commentHeader(String titleSuffix) {
    return brandChrome().botHeading(2, botIdentity, titleSuffix) + "\n\n";
  }

  /** Renders the suggestion-only disclaimer followed by the compact {@link BrandChrome} footer. */
  protected String commentFooter(String disclaimer) {
    return "\n\n\n---\n"
        + disclaimer
        + "\n\n"
        + brandChrome().summaryFooter(botIdentity, List.of());
  }
}
