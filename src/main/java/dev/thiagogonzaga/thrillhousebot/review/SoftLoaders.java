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

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.ProjectStackResolver;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettings;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettingsResolver;
import io.quarkus.logging.Log;
import java.util.List;
import java.util.Optional;

/**
 * Best-effort loaders shared by the review path and the on-request suggestion commands ({@code
 * /describe}, {@code /changelog}, {@code /add-docs}). Each fetch degrades to empty/null on failure
 * — enrichment context must never fail the operation — so the soft fetch-and-degrade lives here
 * once instead of being copy-pasted into every caller. {@code context} labels the operation in
 * logs.
 */
final class SoftLoaders {

  private static final String ACCEPT = "application/vnd.github+json";

  private SoftLoaders() {}

  /** The PR's current title/body/refs, or {@code null} if it could not be fetched. */
  static GitHubPullRequestClient.PullRequestDetails pullRequest(
      GitHubPullRequestClient prClient,
      String auth,
      String owner,
      String repo,
      int prNumber,
      String context) {
    try {
      return prClient.getPullRequest(auth, ACCEPT, owner, repo, prNumber);
    } catch (RuntimeException e) {
      Log.warnf(e, "Failed to fetch PR for %s on %s/%s #%d", context, owner, repo, prNumber);
      return null;
    }
  }

  /**
   * The PR's changed files, or an empty list if they could not be fetched. The content of every
   * file {@code withheld} names is taken out before the list is returned (#1959), so no caller can
   * render or send it.
   */
  static List<GitHubPullRequestClient.FileDiff> files(
      GitHubPullRequestClient prClient,
      String auth,
      AbstractPrSuggestionGenerator.CommandTarget target,
      int prNumber,
      String context,
      WithheldFiles.Globs withheld) {
    return listedFiles(prClient, auth, target, prNumber, context, withheld).orElse(List.of());
  }

  /**
   * {@link #files} that tells a pull request whose files could not be listed, which is empty, from
   * one that changes none: a caller that reads a file by its path needs the list to know a withheld
   * file under the name a rename gave it.
   */
  static Optional<List<GitHubPullRequestClient.FileDiff>> listedFiles(
      GitHubPullRequestClient prClient,
      String auth,
      AbstractPrSuggestionGenerator.CommandTarget target,
      int prNumber,
      String context,
      WithheldFiles.Globs withheld) {
    var owner = target.owner();
    var repo = target.repo();
    try {
      return Optional.of(
          withheld
              .screen(prClient.getPullRequestFiles(auth, ACCEPT, owner, repo, prNumber))
              .files());
    } catch (RuntimeException e) {
      Log.warnf(e, "Failed to fetch PR files for %s on %s/%s #%d", context, owner, repo, prNumber);
      return Optional.empty();
    }
  }

  /**
   * The files whose content is never sent to the model for {@code target}'s repository: the
   * deployment's list and what the repository adds. The settings come from the resolver's cache
   * after the first read, so a command may ask more than once.
   */
  static WithheldFiles.Globs withheld(
      ReviewDiffFormatter diffFormatter,
      RepoSettingsResolver resolver,
      AbstractPrSuggestionGenerator.CommandTarget target,
      String context) {
    return diffFormatter.withheld(
        repoSettings(
            resolver,
            target.owner(),
            target.repo(),
            target.defaultBranch(),
            target.installationId(),
            context));
  }

  /** The detected project stack, or empty when it could not be resolved. */
  static String projectStack(
      ProjectStackResolver resolver,
      String owner,
      String repo,
      String defaultBranch,
      long installationId,
      String context) {
    try {
      return resolver.resolve(owner, repo, defaultBranch, installationId);
    } catch (RuntimeException e) {
      Log.warnf(e, "Project stack resolution failed for %s, continuing without it", context);
      return "";
    }
  }

  /**
   * The resolved repository instructions, or {@link
   * InstructionsResolver.ResolvedInstructions#EMPTY}.
   */
  static InstructionsResolver.ResolvedInstructions instructions(
      InstructionsResolver resolver,
      String owner,
      String repo,
      String defaultBranch,
      long installationId,
      String context) {
    try {
      return resolver.resolve(owner, repo, defaultBranch, installationId);
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Instructions resolution failed for %s on %s/%s, continuing without them",
          context,
          owner,
          repo);
      return InstructionsResolver.ResolvedInstructions.EMPTY;
    }
  }

  /**
   * The repository's own structured settings, or {@link RepoSettings#EMPTY}. The resolver already
   * degrades internally; this wrapper is the outer guarantee that no per-repo configuration problem
   * can reach the review pipeline.
   */
  static RepoSettings repoSettings(
      RepoSettingsResolver resolver,
      String owner,
      String repo,
      String defaultBranch,
      long installationId,
      String context) {
    try {
      var settings = resolver.resolve(owner, repo, defaultBranch, installationId);
      return settings != null ? settings : RepoSettings.EMPTY;
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Repository config resolution failed for %s on %s/%s, continuing with the global settings",
          context,
          owner,
          repo);
      return afterFailedRead(resolver, owner, repo, installationId);
    }
  }

  /**
   * The settings to go on with after {@code resolver} failed outright: the deployment's, with the
   * repository's withheld-files list as it was read last, or marked as not known (#1959).
   */
  private static RepoSettings afterFailedRead(
      RepoSettingsResolver resolver, String owner, String repo, long installationId) {
    try {
      var kept = resolver.afterFailedRead(owner, repo, installationId);
      return kept != null ? kept : RepoSettings.EMPTY;
    } catch (RuntimeException _) {
      return RepoSettings.EMPTY.withWithheldFiles(List.of(), true);
    }
  }
}
