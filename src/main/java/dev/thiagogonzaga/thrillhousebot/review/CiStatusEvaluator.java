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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCheckRunClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubTokenReads;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.eclipse.microprofile.rest.client.inject.RestClient;

/**
 * Resolves a PR's required status-check contexts and evaluates which CI checks on a commit are
 * offending (pending, failing, or missing) — the deterministic, read-only input the review verdict
 * uses to hold approval back until required CI is green.
 */
@ApplicationScoped
public class CiStatusEvaluator {

  private static final String ACCEPT = "application/vnd.github+json";
  private static final String CHECK_STATUS_COMPLETED = "completed";
  private static final String CONCLUSION_FAILURE = "failure";
  private static final String CI_SUCCESS = "success";
  private static final String CI_PENDING = "pending";
  private static final String CI_FAILING = "failing";
  private static final Set<String> PASSING_CONCLUSIONS = Set.of(CI_SUCCESS, "skipped", "neutral");

  /**
   * The workflow runs of one commit, read only when a GitHub Actions check run on it completed
   * without passing.
   */
  @FunctionalInterface
  interface CommitRunListing {
    List<GitHubTokenReads.CommitRun> of(String auth, String owner, String repo, String headSha);
  }

  private static final CommitRunListing NO_COMMIT_RUNS = (auth, owner, repo, headSha) -> List.of();

  private final GitHubCheckRunClient checkRunClient;

  private final CommitRunListing commitRuns;

  // Slug tokens of the configured "<slug>[bot]" logins, used for check/app matching.
  private final Set<String> botTokens;

  private final CiGatingMode ciGating;

  // Whether CI is read for an opt-in review context — the CI-failure context (#59) or the
  // static-analysis context (#34) — even when the gate itself is off; with the gate on, the checks
  // it reads already carry everything either context needs.
  private final boolean readForContext;

  @Inject
  public CiStatusEvaluator(
      @RestClient GitHubCheckRunClient checkRunClient,
      GitHubTokenReads tokenReads,
      BotIdentity botIdentity,
      ThrillhouseConfig config) {
    this(
        checkRunClient,
        tokenReads::commitWorkflowRuns,
        botIdentity,
        CiGatingMode.parse(config.review().ciGating()),
        config.review().ciContext().enabled() || config.review().staticAnalysis().enabled());
  }

  /** Visible for tests; defaults to fail-closed {@link CiGatingMode#STRICT}. */
  CiStatusEvaluator(GitHubCheckRunClient checkRunClient, BotIdentity botIdentity) {
    this(checkRunClient, botIdentity, CiGatingMode.STRICT);
  }

  CiStatusEvaluator(
      GitHubCheckRunClient checkRunClient, BotIdentity botIdentity, CiGatingMode ciGating) {
    this(checkRunClient, botIdentity, ciGating, false);
  }

  CiStatusEvaluator(
      GitHubCheckRunClient checkRunClient,
      BotIdentity botIdentity,
      CiGatingMode ciGating,
      boolean readForContext) {
    this(checkRunClient, NO_COMMIT_RUNS, botIdentity, ciGating, readForContext);
  }

  CiStatusEvaluator(
      GitHubCheckRunClient checkRunClient,
      CommitRunListing commitRuns,
      BotIdentity botIdentity,
      CiGatingMode ciGating,
      boolean readForContext) {
    this.readForContext = readForContext;
    this.checkRunClient = checkRunClient;
    this.commitRuns = commitRuns;
    this.botTokens =
        botIdentity.logins().stream()
            .map(CiStatusEvaluator::loginToken)
            .collect(Collectors.toUnmodifiableSet());
    this.ciGating = ciGating == null ? CiGatingMode.STRICT : ciGating;
  }

  /**
   * The slug part of a {@code <slug>[bot]} login, used as the substring token for check matching.
   */
  private static String loginToken(String login) {
    return login.endsWith("[bot]") ? login.substring(0, login.length() - "[bot]".length()) : login;
  }

  /**
   * Resolves the required status-check contexts for the PR's target branch. The contexts come from
   * two GitHub mechanisms, unioned: repository/organization <em>rulesets</em> (modern; needs only
   * read access) and <em>classic branch protection</em> (legacy; needs admin). Returns an empty
   * {@link Optional} — which the caller maps to {@code null}, gating on every check — only when
   * neither mechanism governs the branch or both lookups fail. When CI gating is {@link
   * CiGatingMode#OFF}, returns a present empty list without calling GitHub.
   */
  Optional<List<String>> resolveRequiredContexts(
      String auth, String owner, String repo, String baseBranch) {
    if (!ciGating.evaluatesCi()) {
      return Optional.of(List.of());
    }
    if (baseBranch == null || baseBranch.isBlank()) {
      return Optional.empty();
    }
    String branch = baseBranch;

    var contexts = new LinkedHashSet<String>();
    boolean resolved = false;
    var fromRulesets = requiredContextsFromRulesets(auth, owner, repo, branch);
    if (fromRulesets.isPresent()) {
      resolved = true;
      contexts.addAll(fromRulesets.get());
    }
    var fromClassic = requiredContextsFromClassicProtection(auth, owner, repo, branch);
    if (fromClassic.isPresent()) {
      resolved = true;
      contexts.addAll(fromClassic.get());
    }

    return resolved ? Optional.of(List.copyOf(contexts)) : Optional.empty();
  }

  /**
   * Required contexts declared by rulesets governing {@code branch}. An empty {@link Optional}
   * means no ruleset applies (or the lookup failed); a present-but-empty list means a ruleset
   * applies but mandates no status checks.
   */
  private Optional<List<String>> requiredContextsFromRulesets(
      String auth, String owner, String repo, String branch) {
    try {
      var rules = checkRunClient.getBranchRules(auth, ACCEPT, owner, repo, branch);
      if (rules == null || rules.isEmpty()) {
        return Optional.empty();
      }
      var contexts = new ArrayList<String>();
      for (var rule : rules) {
        if (rule.isRequiredStatusChecks() && rule.parameters() != null) {
          for (var check : rule.parameters().requiredStatusChecks()) {
            if (check.context() != null) {
              contexts.add(check.context());
            }
          }
        }
      }
      return Optional.of(contexts);
    } catch (Exception e) {
      Log.warnf(
          e, "Could not fetch branch rules (rulesets) for %s; trying classic protection", branch);
      return Optional.empty();
    }
  }

  /**
   * Required contexts declared by classic branch protection. An empty {@link Optional} means the
   * branch is not protected this way — expected, not an error, for ruleset-only repositories — or
   * the lookup failed.
   */
  private Optional<List<String>> requiredContextsFromClassicProtection(
      String auth, String owner, String repo, String branch) {
    try {
      var protection = checkRunClient.getRequiredStatusChecks(auth, ACCEPT, owner, repo, branch);
      return protection == null ? Optional.empty() : Optional.of(protection.contexts());
    } catch (Exception e) {
      // A 404 here is normal when the repo uses rulesets instead of classic branch protection.
      Log.debugf(e, "No classic branch protection for %s", branch);
      return Optional.empty();
    }
  }

  /**
   * The outcome of evaluating a commit's CI: the <em>offending</em> checks (pending, failing, or
   * missing), whether a CI source could not be read at all, and whether the required-context set
   * was actually resolved. The first two both hold the APPROVE decision back but are distinct
   * concepts — unreadable is not a check — so the verdict and the rendered summary can treat them
   * separately. {@code requiredContextsKnown} is false in fail-closed gate-all mode (the required
   * set could not be resolved, so every check is gated): the rendered copy then drops the word
   * "required", which would misdescribe checks branch protection never named.
   */
  record CiEvaluation(
      List<ReviewResult.CiCheck> offendingChecks,
      boolean unreadable,
      boolean requiredContextsKnown,
      CiFailures failures) {

    CiEvaluation {
      failures = failures == null ? CiFailures.NONE : failures;
    }

    /** An evaluation that carries no CI-failure detail for the review context. */
    CiEvaluation(
        List<ReviewResult.CiCheck> offendingChecks,
        boolean unreadable,
        boolean requiredContextsKnown) {
      this(offendingChecks, unreadable, requiredContextsKnown, CiFailures.NONE);
    }

    /**
     * Convenience for callers/tests that predate the required-context flag: assumes the required
     * set was resolved, so rendered copy keeps the accurate "required" wording.
     */
    CiEvaluation(List<ReviewResult.CiCheck> offendingChecks, boolean unreadable) {
      this(offendingChecks, unreadable, true);
    }
  }

  /**
   * A check that had completed without passing when CI was read, with what it reported about itself
   * — the raw material of the opt-in CI-failure review context (#59). {@code checkRunId} is {@code
   * 0} for a commit status, which has no annotations or log to fetch; {@code appSlug} names the
   * check run's app ({@code github-actions} for an Actions job) and is {@code null} for a status.
   * Every text field is written by the checked code's own tooling and is untrusted.
   */
  record FailedCheck(
      String name,
      String conclusion,
      long checkRunId,
      String appSlug,
      String title,
      String summary,
      int annotationsCount) {}

  /**
   * A check run that had completed and attached annotations when CI was read, passing or not — the
   * raw material of the opt-in static-analysis review context (#34): a Code Scanning check (named
   * after its tool, such as "CodeQL") or a linter that annotates. {@code appSlug} names the check
   * run's app ({@code github-actions} for an Actions job). Its name and conclusion are written by
   * the checked code's own tooling and are untrusted.
   */
  record AnnotatedCheck(String name, String conclusion, long checkRunId, String appSlug) {}

  /**
   * The failing and still-pending checks one CI read saw, required or not, the bot's own excluded,
   * deduplicated by name across the Check Runs and Commit Status APIs. Unlike the offending list,
   * this is not filtered to the required contexts: an optional lint job that fails still explains a
   * defect. {@code reported} counts the checks the read saw in any state, passing ones included, so
   * a read made before GitHub created any check is told apart from one that saw them all finish
   * (#1092). {@code annotated} lists the check runs that had completed with annotations, failed
   * ones included, in the order the read saw them (#34).
   */
  record CiFailures(
      List<FailedCheck> failed, int pending, int reported, List<AnnotatedCheck> annotated) {
    static final CiFailures NONE = new CiFailures(List.of(), 0, 0);

    CiFailures {
      failed = List.copyOf(failed);
      annotated = List.copyOf(annotated);
    }

    /** A reading that saw no annotated check. */
    CiFailures(List<FailedCheck> failed, int pending, int reported) {
      this(failed, pending, reported, List.of());
    }

    /** Failures and pending checks with nothing else known to have reported. */
    CiFailures(List<FailedCheck> failed, int pending) {
      this(failed, pending, failed.size() + pending);
    }
  }

  /**
   * The whole gate read for one head: the required contexts of the base branch, then the checks on
   * the commit against them. The verdict path and the CI-hold re-evaluation (#825) both go through
   * here, so a hold and the completion that lifts it are decided on the same data.
   */
  CiEvaluation evaluate(String auth, String owner, String repo, String commitSha, String baseRef) {
    List<String> requiredContexts =
        resolveRequiredContexts(auth, owner, repo, baseRef).orElse(null);
    return evaluateCiChecks(auth, owner, repo, commitSha, requiredContexts);
  }

  /**
   * Evaluates the CI checks on {@code commitSha}: the <em>offending</em> ones — pending, failing,
   * or (when required) missing entirely — plus whether either CI source could not be read. Passing
   * checks are deliberately excluded so the caller can gate APPROVE on a non-empty result; a
   * successful required check is recorded in {@code seen} so it is not later mistaken for a missing
   * one. When CI gating is {@link CiGatingMode#OFF}, returns a clear evaluation without fetching.
   */
  CiEvaluation evaluateCiChecks(
      String auth, String owner, String repo, String commitSha, List<String> requiredContexts) {
    if (!ciGating.evaluatesCi() && !readForContext) {
      return new CiEvaluation(List.of(), false, true);
    }
    var offending = new ArrayList<ReviewResult.CiCheck>();
    // Required contexts that reported in any state, so the missing-check pass does not re-flag a
    // green check as pending.
    var seen = new HashSet<String>();
    // Contexts already recorded as offending, so a check reported through BOTH the Check Runs API
    // and the Commit Status API is not listed twice.
    var offendingNames = new HashSet<String>();

    var tracker =
        new OffendingTracker(
            requiredContexts,
            seen,
            offendingNames,
            offending,
            new LinkedHashMap<>(),
            new HashSet<>(),
            new HashSet<>(),
            new LinkedHashMap<>());
    var checkRunsReadable =
        collectReadable(
            () -> currentCheckRuns(auth, owner, repo, commitSha),
            run -> addOffendingCheckRun(run, tracker),
            "check runs for commit " + commitSha);

    var statusReadable =
        collectReadable(
            () -> checkRunClient.getAllCombinedStatus(auth, ACCEPT, owner, repo, commitSha),
            status -> addOffendingStatus(status, tracker),
            "combined status for commit " + commitSha);

    var failures = tracker.failures();
    if (!ciGating.evaluatesCi()) {
      // Read only for the review context: the gate is off, so nothing here may hold approval.
      return new CiEvaluation(List.of(), false, true, failures);
    }

    addMissingRequiredChecks(requiredContexts, seen, offending);

    // GitHub returns an empty list, never null, past the last page — an exception or null body
    // means the source was unreadable, which must hold approval even in gate-specific mode.
    boolean unreadable = !checkRunsReadable || !statusReadable;
    return new CiEvaluation(offending, unreadable, requiredContexts != null, failures);
  }

  /**
   * The failing and still-pending check runs on {@code commitSha} now, read with one call and
   * nothing else: no required contexts, no commit statuses (#1092). The review's CI-failure section
   * is re-read through here after the model call, when a check was still running at review start.
   * Empty when the call fails, so the caller keeps the reading it already has.
   */
  Optional<CiFailures> checkRunFailures(String auth, String owner, String repo, String commitSha) {
    var tracker =
        new OffendingTracker(
            null,
            new HashSet<>(),
            new HashSet<>(),
            new ArrayList<>(),
            new LinkedHashMap<>(),
            new HashSet<>(),
            new HashSet<>(),
            new LinkedHashMap<>());
    var readable =
        collectReadable(
            () -> currentCheckRuns(auth, owner, repo, commitSha),
            run -> addOffendingCheckRun(run, tracker),
            "check runs for commit " + commitSha);
    return readable ? Optional.of(tracker.failures()) : Optional.empty();
  }

  /**
   * The check runs of {@code commitSha}, with those of a replaced workflow run judged by the run
   * that replaced it ({@link SupersededCheckRuns}). The workflow runs are listed only when a GitHub
   * Actions check run completed without passing, since only such a check belongs to a workflow run;
   * when that listing fails, every check run stands as reported.
   */
  private List<GitHubCheckRunClient.CheckRunsResponse.CheckRun> currentCheckRuns(
      String auth, String owner, String repo, String commitSha) {
    var checkRuns = checkRunClient.getAllCheckRuns(auth, ACCEPT, owner, repo, commitSha);
    if (checkRuns.stream()
        .noneMatch(
            run ->
                SupersededCheckRuns.didNotPass(run)
                    && isActionsCheck(run)
                    && !isThrillhouseBotCheck(run.name(), run.app()))) {
      return checkRuns;
    }
    try {
      return SupersededCheckRuns.judge(checkRuns, commitRuns.of(auth, owner, repo, commitSha));
    } catch (Exception e) {
      Log.warnf(
          e,
          "Failed to list the workflow runs for commit %s; every check run counts as reported",
          commitSha);
      return checkRuns;
    }
  }

  /**
   * Applies {@code consume} to every row from {@code fetchAll} (the client's paging helper) and
   * reports whether the fetch was actually readable. Returns {@code false} when the call throws —
   * including the client's null-body-means-unreadable signal — so the caller can tell "no checks"
   * from "could not read" (GitHub returns an empty list, never null, when there are none).
   */
  private <T> boolean collectReadable(
      Supplier<List<T>> fetchAll, Consumer<T> consume, String what) {
    try {
      fetchAll.get().forEach(consume);
      return true;
    } catch (Exception e) {
      Log.warnf(e, "Failed to fetch %s", what);
      return false;
    }
  }

  /**
   * Mutable state threaded through one {@link #evaluateCiChecks} call as both CI sources are
   * walked: the required contexts to gate against, the contexts seen in any state (so the
   * missing-check pass does not re-flag them), the names already recorded as offending (deduped
   * across the Check Runs and Commit Status APIs), and the offending list itself.
   */
  private record OffendingTracker(
      List<String> requiredContexts,
      Set<String> seen,
      Set<String> offendingNames,
      List<ReviewResult.CiCheck> offending,
      Map<String, FailedCheck> failed,
      Set<String> pending,
      Set<String> reported,
      Map<Long, AnnotatedCheck> annotated) {

    /**
     * Records a non-bot check for the review context, required or not: its failure detail the first
     * time a name fails (the check-run source is walked first and carries the richer detail), or
     * its name while it is still pending.
     */
    void noteForContext(String name, String ciStatus, Supplier<FailedCheck> failure) {
      if (name == null) {
        return;
      }
      reported.add(name);
      if (CI_FAILING.equals(ciStatus)) {
        failed.computeIfAbsent(name, ignored -> failure.get());
      } else if (CI_PENDING.equals(ciStatus)) {
        pending.add(name);
      }
    }

    /**
     * Records a non-bot, completed check run that reports annotations, once per run: two runs that
     * share a name (a job of that name in two workflows) are both kept (#34).
     */
    void noteAnnotated(GitHubCheckRunClient.CheckRunsResponse.CheckRun run) {
      var output = run.output();
      if (run.name() == null || output == null || output.annotationsCount() <= 0) {
        return;
      }
      annotated.putIfAbsent(
          run.id(),
          new AnnotatedCheck(
              run.name(), run.conclusion(), run.id(), run.app() == null ? null : run.app().slug()));
    }

    /** The context snapshot; a name that failed in one source is not also counted pending. */
    CiFailures failures() {
      var stillPending = new HashSet<>(pending);
      stillPending.removeAll(failed.keySet());
      return new CiFailures(
          List.copyOf(failed.values()),
          stillPending.size(),
          reported.size(),
          List.copyOf(annotated.values()));
    }
  }

  private void addOffendingCheckRun(
      GitHubCheckRunClient.CheckRunsResponse.CheckRun run, OffendingTracker tracker) {
    var isBotCheck = isThrillhouseBotCheck(run.name(), run.app());
    var ciStatus = classifyCheckRun(run.status(), run.conclusion());
    if (!isBotCheck) {
      tracker.noteForContext(run.name(), ciStatus, () -> failedCheck(run));
      if (!CI_PENDING.equals(ciStatus)) {
        tracker.noteAnnotated(run);
      }
    }
    addOffending(run.name(), isBotCheck, ciStatus, "check-run", run.conclusion(), tracker);
  }

  private void addOffendingStatus(
      GitHubCheckRunClient.CombinedStatus.StatusDetail status, OffendingTracker tracker) {
    var isBotCheck = isThrillhouseBotCheck(status.context(), null);
    var ciStatus = classifyStatus(status.state());
    if (!isBotCheck) {
      tracker.noteForContext(
          status.context(),
          ciStatus,
          () ->
              new FailedCheck(
                  status.context(), status.state(), 0L, null, null, status.description(), 0));
    }
    addOffending(status.context(), isBotCheck, ciStatus, "status", status.state(), tracker);
  }

  private static FailedCheck failedCheck(GitHubCheckRunClient.CheckRunsResponse.CheckRun run) {
    var output = run.output();
    return new FailedCheck(
        run.name(),
        run.conclusion(),
        run.id(),
        run.app() == null ? null : run.app().slug(),
        output == null ? null : output.title(),
        output == null ? null : output.summary(),
        output == null ? 0 : output.annotationsCount());
  }

  /**
   * Shared offending-check gating for both CI sources: skip the bot's own and non-required checks,
   * record the context as seen (so the missing-check pass does not re-flag it), and add it to the
   * offending list — deduped by name across the Check Runs and Commit Status APIs — unless it is a
   * confirmed pass.
   */
  private void addOffending(
      String name,
      boolean isBotCheck,
      String ciStatus,
      String type,
      String rawConclusion,
      OffendingTracker tracker) {
    if (isBotCheck || isNotRequired(name, tracker.requiredContexts())) {
      return;
    }
    tracker.seen().add(name);
    if (!CI_SUCCESS.equals(ciStatus) && tracker.offendingNames().add(name)) {
      tracker.offending().add(new ReviewResult.CiCheck(name, type, ciStatus, rawConclusion));
    }
  }

  /** Required contexts that never reported are implicitly pending. */
  private void addMissingRequiredChecks(
      List<String> requiredContexts, Set<String> seen, List<ReviewResult.CiCheck> offending) {
    if (requiredContexts == null) {
      return;
    }
    for (String required : requiredContexts) {
      // seen.add is false when the context already reported (or is a duplicate entry) — skip those.
      if (!isThrillhouseBotCheck(required, null) && seen.add(required)) {
        offending.add(new ReviewResult.CiCheck(required, "missing", CI_PENDING, null));
      }
    }
  }

  private static boolean isNotRequired(String name, List<String> requiredContexts) {
    return requiredContexts != null && !requiredContexts.contains(name);
  }

  /** Whether {@code run} is a job of a GitHub Actions workflow run. */
  private static boolean isActionsCheck(GitHubCheckRunClient.CheckRunsResponse.CheckRun run) {
    return run.app() != null
        && CiFailureContextResolver.GITHUB_ACTIONS_APP.equalsIgnoreCase(run.app().slug());
  }

  /** Whether {@code run} completed without passing. */
  static boolean failed(GitHubCheckRunClient.CheckRunsResponse.CheckRun run) {
    return CI_FAILING.equals(classifyCheckRun(run.status(), run.conclusion()));
  }

  /** Maps a check-run status/conclusion pair to one of success/pending/failing. */
  private static String classifyCheckRun(String status, String conclusion) {
    if (!CHECK_STATUS_COMPLETED.equalsIgnoreCase(status)) {
      return CI_PENDING;
    }
    if (conclusion == null || !PASSING_CONCLUSIONS.contains(conclusion.toLowerCase(Locale.ROOT))) {
      return CI_FAILING;
    }
    return CI_SUCCESS;
  }

  /** Maps a commit-status state to one of success/pending/failing. */
  private static String classifyStatus(String state) {
    if (CI_SUCCESS.equalsIgnoreCase(state)) {
      return CI_SUCCESS;
    }
    if (CONCLUSION_FAILURE.equalsIgnoreCase(state) || "error".equalsIgnoreCase(state)) {
      return CI_FAILING;
    }
    // "pending", null, or any unrecognized state is not a confirmed pass — only an explicit
    // "success" clears the gate.
    return CI_PENDING;
  }

  private boolean isThrillhouseBotCheck(
      String name, GitHubCheckRunClient.CheckRunsResponse.CheckRun.App app) {
    if (name != null
        && (name.equalsIgnoreCase(CheckRunManager.CHECK_NAME) || containsBotToken(name))) {
      return true;
    }
    return app != null && (containsBotToken(app.slug()) || containsBotToken(app.name()));
  }

  // Substring test, not BotIdentity.matches: a check's app slug/name lacks the "[bot]" suffix,
  // so an exact login match would never recognise the bot's own check.
  private boolean containsBotToken(String value) {
    if (value == null) {
      return false;
    }
    var lower = value.toLowerCase(Locale.ROOT);
    return botTokens.stream().anyMatch(lower::contains);
  }
}
