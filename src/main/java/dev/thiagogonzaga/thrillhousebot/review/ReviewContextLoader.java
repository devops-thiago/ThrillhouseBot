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
import dev.thiagogonzaga.thrillhousebot.config.ActiveModelSettings;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSessionPersistence;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubLabelClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.ProjectStackResolver;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettings;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettingsResolver;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.Throwables;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.eclipse.microprofile.rest.client.inject.RestClient;

/**
 * Loads everything a review reads from GitHub and persistence before the AI is called — the diff,
 * base comparison, prior reviews/comments, persisted prior findings, repository instructions,
 * existing labels, project stack, the definition sites of the config keys the PR's documentation
 * names, and the patch coverage of the diff — and computes the first-visible / has-context signals.
 * Extracted from {@code ReviewOrchestrator} as the read side of the pipeline; every fetch fails
 * soft exactly as before, except the PR-files fetch whose failure must reach the caller.
 *
 * <p>When token budgeting is on ({@code max-input-tokens > 0}), the legacy line-capped mega-diff
 * and base comparison are not loaded: {@link DiffBudgetPlanner} owns what the model sees and shared
 * prompt overhead excludes the uncapped base comparison that multi-call batches drop anyway.
 */
@ApplicationScoped
public class ReviewContextLoader {

  private static final String ACCEPT = "application/vnd.github+json";

  private final GitHubPullRequestClient prClient;
  private final GitHubReviewClient reviewClient;
  private final ReviewListing reviewListing;
  private final GitHubCommentClient commentClient;
  private final InstructionsResolver instructionsResolver;
  private final RepoSettingsResolver repoSettingsResolver;
  private final ProjectStackResolver projectStackResolver;
  private final ReviewDiffFormatter diffFormatter;
  private final PrLabeler labeler;
  private final FollowUpAnalyzer followUpAnalyzer;
  private final BugFixContextResolver bugFixContextResolver;
  private final ConfigKeyContextResolver configKeyContextResolver;
  private final PatchCoverageResolver patchCoverageResolver;
  private final ReviewSessionPersistence sessionPersistence;
  private final BotIdentity botIdentity;
  private final ActiveModelSettings activeModel;
  private final SupersededFindingsCarryover carryover;
  private final FindingStates findingStates;
  private final VerifiedWritersResolver verifiedWritersResolver;

  @Inject
  public ReviewContextLoader(
      GitHubPullRequestClient prClient,
      @RestClient GitHubReviewClient reviewClient,
      ReviewListing reviewListing,
      @RestClient GitHubCommentClient commentClient,
      InstructionsResolver instructionsResolver,
      RepoSettingsResolver repoSettingsResolver,
      ProjectStackResolver projectStackResolver,
      ReviewDiffFormatter diffFormatter,
      PrLabeler labeler,
      FollowUpAnalyzer followUpAnalyzer,
      BugFixContextResolver bugFixContextResolver,
      ConfigKeyContextResolver configKeyContextResolver,
      PatchCoverageResolver patchCoverageResolver,
      ReviewSessionPersistence sessionPersistence,
      BotIdentity botIdentity,
      ActiveModelSettings activeModel,
      SupersededFindingsCarryover carryover,
      FindingStates findingStates,
      VerifiedWritersResolver verifiedWritersResolver) {
    this.prClient = prClient;
    this.reviewClient = reviewClient;
    this.reviewListing = reviewListing;
    this.commentClient = commentClient;
    this.instructionsResolver = instructionsResolver;
    this.repoSettingsResolver = repoSettingsResolver;
    this.projectStackResolver = projectStackResolver;
    this.diffFormatter = diffFormatter;
    this.labeler = labeler;
    this.followUpAnalyzer = followUpAnalyzer;
    this.bugFixContextResolver = bugFixContextResolver;
    this.configKeyContextResolver = configKeyContextResolver;
    this.patchCoverageResolver = patchCoverageResolver;
    this.sessionPersistence = sessionPersistence;
    this.botIdentity = botIdentity;
    this.findingStates = findingStates;
    this.activeModel = activeModel;
    this.carryover = carryover;
    this.verifiedWritersResolver = verifiedWritersResolver;
  }

  /**
   * GitHub's authoritative PR-level file/line totals, read from the pulls endpoint. Preferred over
   * the ignore-glob-filtered diff counts for the summary's "Changes Overview"; {@code null} when
   * the totals could not be fetched, in which case the summary falls back to the diff-derived
   * counts.
   */
  public record PrTotals(int filesChanged, int additions, int deletions) {}

  /**
   * Everything the review pipeline reads before the model call, loaded once up front.
   *
   * @param previousRoundHeadUnchanged true only when this review's head commit is provably the one
   *     the round it reports on reviewed ({@link #previousRoundHeadSha}); false when the head moved
   *     or that cannot be established. Nothing can be superseded on an unchanged head (#932).
   * @param verifiedWriters the authors of {@code inlineComments} and {@code conversationComments}
   *     GitHub confirmed hold write access; only their replies and directives can close, clear or
   *     decline a finding
   * @param repositoryListing the review's one listing of the repository at its head, read on first
   *     use by the ignore-glob check or the evidence round, whichever asks first (#1659); {@link
   *     CitedLocationResolver.RepositoryListing#NONE} when the context was built without one, and
   *     the evidence round then lists the tree itself
   * @param priorReviewsRead false when the pull request's reviews could not be listed, so an empty
   *     {@code priorReviews} says nothing; a review found later cannot then be told apart from one
   *     posted before this round began (#1767)
   * @param roundId the review session this review runs as, which orders it among the prior rounds;
   *     {@code null} when not known
   * @param priorRoundIds the review session each of {@code priorAiResponses} ran as, in the same
   *     order; {@code null} for findings only a row holds and whose round it does not know. A
   *     history whose two lists differ in length says nothing about any round's order
   * @param openFindingsUnread whether findings a stored row holds open may be missing here: the
   *     rows could not be read on a pull request reviewed before, or one of no stored round has no
   *     file, so nothing can place it ({@link UnrecordedFindings#unplaced}, #1437)
   * @param heldUntilPush whether {@code openFindingsUnread} is for such a finding with no file: the
   *     hold then lasts until the pull request is pushed to, not for this round alone
   * @param raisedAgain when a review that was not stored raised a finding of {@code
   *     priorAiResponses} again, by the finding's key, where a stored row tells of it ({@link
   *     StoredRounds#raisedAgain}): the copy on the pull request is that review's
   * @param priorRoundHeads the head each of {@code priorAiResponses} reviewed, in the same order;
   *     {@code null} when not known
   * @param priorRoundEnds when each of {@code priorAiResponses} ended, in the same order: what the
   *     bot posted between its start and then is that round's; {@code null} when not known
   * @param firstClosedOn the head a finding was first closed on, by its key, where the round of
   *     {@code priorAiResponses} that closed it only did so again ({@link
   *     StoredRounds#firstClosedOn})
   * @param raisedHeads the head an open finding was last raised on, by its key, where its stored
   *     row may tell of a newer copy than {@code priorAiResponses} has ({@link
   *     StoredRounds#raisedHeads})
   * @param raisedBefore a time that copy was raised before, by its key, where the row does not name
   *     the review that raised it ({@link StoredRounds#raisedBefore})
   * @param openBefore the keys of the findings whose stored row was open when this review started;
   *     empty when the rows could not be read. A decline of an older round's finding is this
   *     round's own only when its key is here, since the backstop works it out again every round
   *     (#1410)
   * @param declinedBefore the keys of the findings whose stored row said a maintainer declined them
   *     when this review started; empty when the rows could not be read. The same decline of the
   *     effective previous round's finding is not this round's own (#1410)
   * @param withheld the changed files whose content the configuration keeps from the model (#1959):
   *     {@code files} and {@code reviewableFiles} hold them without it, and this holds them as
   *     GitHub gave them, with the list that was applied
   */
  public record ReviewContext(
      List<GitHubPullRequestClient.FileDiff> files,
      String diff,
      String baseComparison,
      int omittedFiles,
      List<GitHubReviewClient.ReviewResponse> priorReviews,
      List<String> priorAiResponseJsons,
      List<ReviewResponse> priorAiResponses,
      boolean isFirstVisibleReview,
      boolean hasContext,
      String previousAiResponseJson,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      String previousFindings,
      InstructionsResolver.ResolvedInstructions instructions,
      PathScopedInstructions pathInstructions,
      List<GitHubLabelClient.Label> repoLabels,
      String projectStack,
      String linkedIssuesContext,
      String configKeyContext,
      String patchCoverage,
      List<GitHubPullRequestClient.FileDiff> reviewableFiles,
      Supplier<DiffLineResolver> lineResolverSupplier,
      PrTotals prTotals,
      List<GitHubCommentClient.IssueComment> conversationComments,
      List<String> unmatchedIgnoreGlobs,
      SupersededFindingsCarryover.Carried carried,
      String coverageArtifactRefusal,
      boolean previousRoundHeadUnchanged,
      VerifiedWriters verifiedWriters,
      List<Instant> priorRoundStarts,
      RepoSettings repoSettings,
      boolean inlineCommentsComplete,
      CitedLocationResolver.RepositoryListing repositoryListing,
      boolean priorReviewsRead,
      Long roundId,
      List<Long> priorRoundIds,
      boolean openFindingsUnread,
      boolean heldUntilPush,
      Map<String, Instant> raisedAgain,
      List<String> priorRoundHeads,
      Map<String, String> raisedHeads,
      Map<String, Instant> raisedBefore,
      List<Instant> priorRoundEnds,
      Map<String, String> firstClosedOn,
      Set<String> openBefore,
      Set<String> declinedBefore,
      WithheldFiles.Screened withheld) {
    public ReviewContext {
      files = List.copyOf(files);
      priorReviews = List.copyOf(priorReviews);
      priorAiResponseJsons = List.copyOf(priorAiResponseJsons);
      priorAiResponses = List.copyOf(priorAiResponses);
      inlineComments = List.copyOf(inlineComments);
      repoLabels = List.copyOf(repoLabels);
      reviewableFiles = List.copyOf(reviewableFiles);
      conversationComments = List.copyOf(conversationComments);
      unmatchedIgnoreGlobs = List.copyOf(unmatchedIgnoreGlobs);
      priorRoundStarts = Collections.unmodifiableList(new ArrayList<>(priorRoundStarts));
      repoSettings = repoSettings == null ? RepoSettings.EMPTY : repoSettings;
      priorRoundIds = Collections.unmodifiableList(new ArrayList<>(priorRoundIds));
      raisedAgain = Map.copyOf(raisedAgain);
      priorRoundHeads = Collections.unmodifiableList(new ArrayList<>(priorRoundHeads));
      raisedHeads = Map.copyOf(raisedHeads);
      raisedBefore = Map.copyOf(raisedBefore);
      priorRoundEnds = Collections.unmodifiableList(new ArrayList<>(priorRoundEnds));
      firstClosedOn = Map.copyOf(firstClosedOn);
      openBefore = Set.copyOf(openBefore);
      declinedBefore = Set.copyOf(declinedBefore);
      withheld = withheld == null ? WithheldFiles.Screened.NONE : withheld;
    }

    /**
     * The reviewable files with the content of each withheld one put back, for the bot's own
     * checks: the security scan, the scrub of what the bot writes and the rule that reports such a
     * file. Never rendered into a prompt, and not what a finding from a model is anchored on.
     */
    List<GitHubPullRequestClient.FileDiff> scanFiles() {
      return withheld.originals().isEmpty() ? reviewableFiles : withheld.scanFiles();
    }

    /**
     * Whether every file the review could have read is one whose content is withheld. No model
     * reads anything of such a pull request, so the review does not approve it.
     */
    public boolean onlyWithheldFiles() {
      return !reviewableFiles.isEmpty()
          && reviewableFiles.stream().allMatch(GitHubPullRequestClient.FileDiff::withheld);
    }

    /** The repository's normalized override, parsed at the review boundary. */
    public CheckFailOn repoCheckFailOn() {
      var raw = repoSettings.checkFailOn();
      if (raw == null) {
        return null;
      }
      var parsed = CheckFailOn.fromString(raw);
      if (parsed.isEmpty()) {
        Log.warnf(
            "Repository config %s: invalid review.check-fail-on '%s'; using deployment setting",
            repoSettings.source(), LogSafe.oneLine(raw));
      }
      return parsed.orElse(null);
    }

    /** Configured review prose language (#1255). */
    public String reviewLanguage() {
      return repoSettings.language();
    }

    /**
     * Starts a context from the two components that have no value meaning "none": the pull
     * request's changed files and the supplier of the line resolver, which a null would only fail
     * on first use. Every other component starts as a pull request with no earlier round and
     * nothing configured: no prior reviews, rounds or comments, no instructions, labels or
     * settings, nothing carried from a superseded run and nothing to disclose.
     */
    public static Builder builder(
        List<GitHubPullRequestClient.FileDiff> files,
        Supplier<DiffLineResolver> lineResolverSupplier) {
      return new Builder(files, lineResolverSupplier);
    }

    /**
     * A builder holding every component of this context, for a copy that changes some of them. A
     * component added to the record must be added here too, or a copy carries its default.
     */
    public Builder toBuilder() {
      return new Builder(files, lineResolverSupplier)
          .diff(diff)
          .baseComparison(baseComparison)
          .omittedFiles(omittedFiles)
          .priorReviews(priorReviews)
          .priorAiResponseJsons(priorAiResponseJsons)
          .priorAiResponses(priorAiResponses)
          .firstVisibleReview(isFirstVisibleReview)
          .hasContext(hasContext)
          .previousAiResponseJson(previousAiResponseJson)
          .inlineComments(inlineComments)
          .previousFindings(previousFindings)
          .instructions(instructions)
          .pathInstructions(pathInstructions)
          .repoLabels(repoLabels)
          .projectStack(projectStack)
          .linkedIssuesContext(linkedIssuesContext)
          .configKeyContext(configKeyContext)
          .patchCoverage(patchCoverage)
          .reviewableFiles(reviewableFiles)
          .prTotals(prTotals)
          .conversationComments(conversationComments)
          .unmatchedIgnoreGlobs(unmatchedIgnoreGlobs)
          .carried(carried)
          .coverageArtifactRefusal(coverageArtifactRefusal)
          .previousRoundHeadUnchanged(previousRoundHeadUnchanged)
          .verifiedWriters(verifiedWriters)
          .priorRoundStarts(priorRoundStarts)
          .repoSettings(repoSettings)
          .inlineCommentsComplete(inlineCommentsComplete)
          .repositoryListing(repositoryListing)
          .priorReviewsRead(priorReviewsRead)
          .roundId(roundId)
          .priorRoundIds(priorRoundIds)
          .openFindingsUnread(openFindingsUnread)
          .heldUntilPush(heldUntilPush)
          .raisedAgain(raisedAgain)
          .priorRoundHeads(priorRoundHeads)
          .raisedHeads(raisedHeads)
          .raisedBefore(raisedBefore)
          .priorRoundEnds(priorRoundEnds)
          .firstClosedOn(firstClosedOn)
          .openBefore(openBefore)
          .declinedBefore(declinedBefore)
          .withheld(withheld);
    }

    /** Builds a {@link ReviewContext} by component name; see {@link ReviewContext#builder}. */
    public static final class Builder {
      private List<GitHubPullRequestClient.FileDiff> files;
      private String diff = "";
      private String baseComparison = "";
      private int omittedFiles;
      private List<GitHubReviewClient.ReviewResponse> priorReviews = List.of();
      private List<String> priorAiResponseJsons = List.of();
      private List<ReviewResponse> priorAiResponses = List.of();
      private boolean firstVisibleReview = true;
      private boolean hasContext;
      private String previousAiResponseJson;
      private List<GitHubReviewClient.PullRequestComment> inlineComments = List.of();
      private String previousFindings = "";
      private InstructionsResolver.ResolvedInstructions instructions =
          InstructionsResolver.ResolvedInstructions.EMPTY;
      private PathScopedInstructions pathInstructions = PathScopedInstructions.NONE;
      private List<GitHubLabelClient.Label> repoLabels = List.of();
      private String projectStack = "";
      private String linkedIssuesContext = "";
      private String configKeyContext = "";
      private String patchCoverage = "";
      private List<GitHubPullRequestClient.FileDiff> reviewableFiles;
      private Supplier<DiffLineResolver> lineResolverSupplier;
      private PrTotals prTotals;
      private List<GitHubCommentClient.IssueComment> conversationComments = List.of();
      private List<String> unmatchedIgnoreGlobs = List.of();
      private SupersededFindingsCarryover.Carried carried =
          SupersededFindingsCarryover.Carried.NONE;
      private String coverageArtifactRefusal = "";
      private boolean previousRoundHeadUnchanged;
      private VerifiedWriters verifiedWriters = VerifiedWriters.none();
      private List<Instant> priorRoundStarts = List.of();
      private Long roundId;
      private List<Long> priorRoundIds = List.of();
      private Map<String, Instant> raisedAgain = Map.of();
      private List<String> priorRoundHeads = List.of();
      private Map<String, String> raisedHeads = Map.of();
      private Map<String, Instant> raisedBefore = Map.of();
      private List<Instant> priorRoundEnds = List.of();
      private Map<String, String> firstClosedOn = Map.of();
      private Set<String> openBefore = Set.of();
      private Set<String> declinedBefore = Set.of();
      private boolean openFindingsUnread;
      private boolean heldUntilPush;
      private RepoSettings repoSettings = RepoSettings.EMPTY;
      private boolean inlineCommentsComplete = true;
      private CitedLocationResolver.RepositoryListing repositoryListing =
          CitedLocationResolver.RepositoryListing.NONE;
      private boolean priorReviewsRead = true;
      private WithheldFiles.Screened withheld = WithheldFiles.Screened.NONE;

      private Builder(
          List<GitHubPullRequestClient.FileDiff> files,
          Supplier<DiffLineResolver> lineResolverSupplier) {
        files(files);
        lineResolverSupplier(lineResolverSupplier);
      }

      public Builder files(List<GitHubPullRequestClient.FileDiff> files) {
        this.files = List.copyOf(files);
        return this;
      }

      public Builder diff(String diff) {
        this.diff = diff;
        return this;
      }

      public Builder baseComparison(String baseComparison) {
        this.baseComparison = baseComparison;
        return this;
      }

      public Builder omittedFiles(int omittedFiles) {
        this.omittedFiles = omittedFiles;
        return this;
      }

      public Builder priorReviews(List<GitHubReviewClient.ReviewResponse> priorReviews) {
        this.priorReviews = List.copyOf(priorReviews);
        return this;
      }

      public Builder priorAiResponseJsons(List<String> priorAiResponseJsons) {
        this.priorAiResponseJsons = List.copyOf(priorAiResponseJsons);
        return this;
      }

      public Builder priorAiResponses(List<ReviewResponse> priorAiResponses) {
        this.priorAiResponses = List.copyOf(priorAiResponses);
        return this;
      }

      /** A pull request with no earlier round is a first visible review, so this starts true. */
      public Builder firstVisibleReview(boolean firstVisibleReview) {
        this.firstVisibleReview = firstVisibleReview;
        return this;
      }

      public Builder hasContext(boolean hasContext) {
        this.hasContext = hasContext;
        return this;
      }

      public Builder previousAiResponseJson(String previousAiResponseJson) {
        this.previousAiResponseJson = previousAiResponseJson;
        return this;
      }

      public Builder inlineComments(List<GitHubReviewClient.PullRequestComment> inlineComments) {
        this.inlineComments = List.copyOf(inlineComments);
        return this;
      }

      public Builder previousFindings(String previousFindings) {
        this.previousFindings = previousFindings;
        return this;
      }

      public Builder instructions(InstructionsResolver.ResolvedInstructions instructions) {
        this.instructions = instructions;
        return this;
      }

      public Builder pathInstructions(PathScopedInstructions pathInstructions) {
        this.pathInstructions = pathInstructions;
        return this;
      }

      public Builder repoLabels(List<GitHubLabelClient.Label> repoLabels) {
        this.repoLabels = List.copyOf(repoLabels);
        return this;
      }

      public Builder projectStack(String projectStack) {
        this.projectStack = projectStack;
        return this;
      }

      public Builder linkedIssuesContext(String linkedIssuesContext) {
        this.linkedIssuesContext = linkedIssuesContext;
        return this;
      }

      public Builder configKeyContext(String configKeyContext) {
        this.configKeyContext = configKeyContext;
        return this;
      }

      public Builder patchCoverage(String patchCoverage) {
        this.patchCoverage = patchCoverage;
        return this;
      }

      /**
       * The files left after the ignore globs. Unset, every file given to the builder is
       * reviewable.
       */
      public Builder reviewableFiles(List<GitHubPullRequestClient.FileDiff> reviewableFiles) {
        this.reviewableFiles = List.copyOf(reviewableFiles);
        return this;
      }

      public Builder lineResolverSupplier(Supplier<DiffLineResolver> lineResolverSupplier) {
        this.lineResolverSupplier =
            Objects.requireNonNull(lineResolverSupplier, "lineResolverSupplier");
        return this;
      }

      /** Null, the default, when the totals could not be fetched. */
      public Builder prTotals(PrTotals prTotals) {
        this.prTotals = prTotals;
        return this;
      }

      public Builder conversationComments(
          List<GitHubCommentClient.IssueComment> conversationComments) {
        this.conversationComments = List.copyOf(conversationComments);
        return this;
      }

      public Builder unmatchedIgnoreGlobs(List<String> unmatchedIgnoreGlobs) {
        this.unmatchedIgnoreGlobs = List.copyOf(unmatchedIgnoreGlobs);
        return this;
      }

      public Builder carried(SupersededFindingsCarryover.Carried carried) {
        this.carried = carried;
        return this;
      }

      public Builder coverageArtifactRefusal(String coverageArtifactRefusal) {
        this.coverageArtifactRefusal = coverageArtifactRefusal;
        return this;
      }

      /** Unset, the head is not provably the one the previous round reviewed (#932). */
      public Builder previousRoundHeadUnchanged(boolean previousRoundHeadUnchanged) {
        this.previousRoundHeadUnchanged = previousRoundHeadUnchanged;
        return this;
      }

      /**
       * Unset, no comment author is confirmed, so no reply or directive closes or declines a
       * finding.
       */
      public Builder verifiedWriters(VerifiedWriters verifiedWriters) {
        this.verifiedWriters = verifiedWriters;
        return this;
      }

      public Builder priorRoundStarts(List<Instant> priorRoundStarts) {
        this.priorRoundStarts = Collections.unmodifiableList(new ArrayList<>(priorRoundStarts));
        return this;
      }

      public Builder repoSettings(RepoSettings repoSettings) {
        this.repoSettings = repoSettings;
        return this;
      }

      /** Unset, the read of the inline comments is taken as complete. */
      public Builder inlineCommentsComplete(boolean inlineCommentsComplete) {
        this.inlineCommentsComplete = inlineCommentsComplete;
        return this;
      }

      public Builder repositoryListing(CitedLocationResolver.RepositoryListing repositoryListing) {
        this.repositoryListing = repositoryListing;
        return this;
      }

      /** Unset, the reviews were listed, so an empty {@code priorReviews} means there are none. */
      public Builder priorReviewsRead(boolean priorReviewsRead) {
        this.priorReviewsRead = priorReviewsRead;
        return this;
      }

      public Builder roundId(Long roundId) {
        this.roundId = roundId;
        return this;
      }

      /** Findings whose round is not known hold a null here. */
      public Builder priorRoundIds(List<Long> priorRoundIds) {
        this.priorRoundIds = Collections.unmodifiableList(new ArrayList<>(priorRoundIds));
        return this;
      }

      public Builder openFindingsUnread(boolean openFindingsUnread) {
        this.openFindingsUnread = openFindingsUnread;
        return this;
      }

      public Builder heldUntilPush(boolean heldUntilPush) {
        this.heldUntilPush = heldUntilPush;
        return this;
      }

      public Builder raisedAgain(Map<String, Instant> raisedAgain) {
        this.raisedAgain = Map.copyOf(raisedAgain);
        return this;
      }

      public Builder priorRoundHeads(List<String> priorRoundHeads) {
        this.priorRoundHeads = Collections.unmodifiableList(new ArrayList<>(priorRoundHeads));
        return this;
      }

      public Builder raisedHeads(Map<String, String> raisedHeads) {
        this.raisedHeads = Map.copyOf(raisedHeads);
        return this;
      }

      public Builder raisedBefore(Map<String, Instant> raisedBefore) {
        this.raisedBefore = Map.copyOf(raisedBefore);
        return this;
      }

      /** A round whose end is not known holds a null here. */
      public Builder priorRoundEnds(List<Instant> priorRoundEnds) {
        this.priorRoundEnds = Collections.unmodifiableList(new ArrayList<>(priorRoundEnds));
        return this;
      }

      public Builder firstClosedOn(Map<String, String> firstClosedOn) {
        this.firstClosedOn = Map.copyOf(firstClosedOn);
        return this;
      }

      public Builder openBefore(Set<String> openBefore) {
        this.openBefore = Set.copyOf(openBefore);
        return this;
      }

      public Builder declinedBefore(Set<String> declinedBefore) {
        this.declinedBefore = Set.copyOf(declinedBefore);
        return this;
      }

      /** The withheld files of {@code files}; {@link WithheldFiles.Screened#NONE} by default. */
      public Builder withheld(WithheldFiles.Screened withheld) {
        this.withheld = Objects.requireNonNull(withheld, "withheld");
        return this;
      }

      public ReviewContext build() {
        return new ReviewContext(
            files,
            diff,
            baseComparison,
            omittedFiles,
            priorReviews,
            priorAiResponseJsons,
            priorAiResponses,
            firstVisibleReview,
            hasContext,
            previousAiResponseJson,
            inlineComments,
            previousFindings,
            instructions,
            pathInstructions,
            repoLabels,
            projectStack,
            linkedIssuesContext,
            configKeyContext,
            patchCoverage,
            reviewableFiles == null ? files : reviewableFiles,
            lineResolverSupplier,
            prTotals,
            conversationComments,
            unmatchedIgnoreGlobs,
            carried,
            coverageArtifactRefusal,
            previousRoundHeadUnchanged,
            verifiedWriters,
            priorRoundStarts,
            repoSettings,
            inlineCommentsComplete,
            repositoryListing,
            priorReviewsRead,
            roundId,
            priorRoundIds,
            openFindingsUnread,
            heldUntilPush,
            raisedAgain,
            priorRoundHeads,
            raisedHeads,
            raisedBefore,
            priorRoundEnds,
            firstClosedOn,
            openBefore,
            declinedBefore,
            withheld);
      }
    }

    /** This context with {@code writers} as the comment authors confirmed to hold write access. */
    public ReviewContext withVerifiedWriters(VerifiedWriters writers) {
      return toBuilder().verifiedWriters(writers).build();
    }

    /**
     * {@link #inlineComments} with whether the read of them is known to be complete. A surface that
     * says whether a carried finding has a thread asks this, so that a thread it does not find in a
     * failed or cut-off read is unknown, not missing.
     */
    public InlineComments inlineCommentsRead() {
      return new InlineComments(inlineComments, inlineCommentsComplete);
    }

    /**
     * Memoized {@link DiffLineResolver} for this review — one construction shared by the finding
     * pipeline, approve backstop, and {@code postReview}.
     */
    public DiffLineResolver lineResolver() {
      return lineResolverSupplier.get();
    }

    /**
     * The prior findings this round reports on — the newest prior AI response that actually raised
     * findings, so a round that legitimately found nothing does not evict the still-open set or its
     * ids ({@link FollowUpAnalyzer#effectivePreviousFindings}). Empty on a first review, when every
     * prior JSON was missing/unparseable, or when no prior round found anything. Parsed once in
     * {@link #load}.
     */
    public List<ReviewResponse.Finding> previousFindingsList() {
      return FollowUpAnalyzer.effectivePreviousFindings(priorAiResponses);
    }

    /**
     * Whether an earlier round is stored for this pull request that could not be read (its stored
     * response was blank or did not parse) and no clean round has been held for it yet. What such a
     * round raised is listed nowhere: not to the model, not among the ids its statuses can name,
     * not to the approve backstop, whatever other rounds were read. So nothing from it can hold the
     * verdict, and a clean round says nothing about it.
     *
     * <p>Each unreadable round is owed one clean round that is held and says so. The round that was
     * held records it ({@link ReviewResponse#heldForUnreadableRound()}), so the rounds are read
     * from the newest back: a round held that way comes first when the hold was given, an
     * unreadable one when it was not. A round that does not approve for a reason of its own (a
     * finding, an open earlier one) is not that round and records nothing, so the hold waits for
     * the first round that would otherwise approve. It is given once, which keeps one unreadable
     * row from holding the pull request for as long as it is stored. A first review stores no
     * round, and a round that was read and raised nothing is a round that was read, so neither is
     * this.
     *
     * <p>A review that may be missing a finding a stored row holds open ({@link
     * #openFindingsUnread}, #1437) is held the same way. That is about its own read, so it is owed
     * to that review alone: the next one reads the rows again.
     */
    public boolean priorRoundsUnreadable() {
      if (openFindingsUnread) {
        return true;
      }
      for (var round : priorAiResponses) {
        if (!FollowUpAnalyzer.isPersistedResponse(round)) {
          return true;
        }
        if (round.heldForUnreadableRound()) {
          return false;
        }
      }
      return false;
    }
  }

  /**
   * Loads the full read-side context for a review. Mirrors the prior inline sequence: diff + base
   * comparison, prior reviews, persisted prior AI responses, the first-visible / has-context
   * signals, inline comments and previous-findings context (only when prior responses exist),
   * repository instructions, existing labels, and project stack.
   *
   * <p>With token budgeting enabled, the line-capped mega-diff and base comparison are skipped
   * ({@code diff} and {@code baseComparison} are empty; line-path {@code omittedFiles} is 0);
   * {@link DiffBudgetPlanner} is authoritative for what the model sees.
   */
  ReviewContext load(String auth, ReviewOrchestrator.ReviewRequest req, ReviewSession session) {
    var listedFiles = fetchPrFiles(auth, req.owner(), req.repo(), req.prNumber());
    var prTotals = fetchPrTotalsForReview(auth, req);
    // One read of the repository's own settings for the whole review: the ignore globs below and
    // the path-scoped review rules further down are both derived from it.
    var repoSettings = resolveRepoSettings(req);
    // #1959: the content of a withheld file is taken out here, before anything reads the list.
    // Everything below works from the screened list; the files as listed stay in `withheld`.
    var withheldGlobs = diffFormatter.withheld(repoSettings);
    var withheld = withheldGlobs.screen(listedFiles);
    var files = withheld.files();
    // Global ∪ per-repo ignore globs, compiled once so the ignore filter is still walked a single
    // time per review; a repo that declares nothing resolves straight back to the global set.
    var ignoreGlobs = diffFormatter.ignoreGlobs(repoSettings.ignoredFiles());
    var reviewableFiles = diffFormatter.reviewableFiles(files, ignoreGlobs);
    // Every changed path too, patch or not: used both for unmatched-glob pre-filtering and as the
    // only paths GitHub opens a thread on (#945, #925).
    var changedPaths = files.stream().map(GitHubPullRequestClient.FileDiff::filename).toList();
    // Which of the repository's own globs excluded nothing in this repository (#481, #1580).
    // Checked against the PR's changed files first so reviews where every glob already matched
    // make no repository-tree call; only leftovers that compile read the tree at the head commit
    // (#1660).
    // One listing of the repository at the head for the whole review, read on first use: by the
    // glob check below when a compilable glob is left over, else by the evidence round (#1659).
    var repositoryListing =
        CitedLocationResolver.RepositoryListing.of(
            prClient, auth, req.owner(), req.repo(), req.commitSha());
    var unmatchedIgnoreGlobs =
        unmatchedIgnoreGlobs(req, repositoryListing, repoSettings.ignoredFiles(), changedPaths);
    // Which declared scopes govern which files, resolved once against the post-ignore-filter list:
    // rules never apply to a file the ignore set already took out of review scope, and no later
    // stage re-walks a glob per finding.
    var pathInstructions =
        PathScopedInstructions.resolve(
            repoSettings,
            reviewableFiles.stream().map(GitHubPullRequestClient.FileDiff::filename).toList());
    var tokenBudgeted = activeModel.maxInputTokens() > 0;
    var diffResult =
        tokenBudgeted
            ? new ReviewDiffFormatter.FormattedDiff("", 0)
            : diffFormatter.buildDiffStringWithStats(files, reviewableFiles);
    var baseComparisonResult =
        tokenBudgeted
            ? new ReviewDiffFormatter.FormattedDiff("", 0)
            : buildBaseComparisonWithStats(
                auth,
                new Comparison(req.owner(), req.repo(), req.baseSha(), req.commitSha(), true),
                ignoreGlobs,
                withheldGlobs);
    var omittedFiles = diffResult.omittedFiles();
    // One DiffLineResolver per review, shared by the finding pipeline / backstop / postReview.
    // Memoized so a no-context path that never touches it (e.g. VerdictBuilder when hasContext is
    // false) does not pay for a full patch parse.
    var patchesByFile = diffFormatter.patchesByReviewableFiles(reviewableFiles);
    // #1321: presence reads a changed file at the head when an anchor runs past its patch.
    var headFiles =
        new HeadFileLines(
            prClient, auth, req.owner(), req.repo(), req.commitSha(), withheld::refuses);

    var listedReviews = fetchPriorReviews(auth, req.owner(), req.repo(), req.prNumber());
    var priorReviews = listedReviews.orElse(List.of());
    // isFirstVisibleReview keys off the summary comment directly, not reviews alone: a first
    // round held back only by pending CI posts the summary comment but no review.
    var isFirstVisibleReview =
        priorReviews.stream()
                .noneMatch(r -> r.user() != null && botIdentity.matches(r.user().login()))
            && !botSummaryCommentExists(auth, req.owner(), req.repo(), req.prNumber());
    var earlier =
        EarlierRounds.read(
            sessionPersistence,
            findingStates,
            followUpAnalyzer,
            botIdentity,
            () -> fetchPullRequestComments(auth, req.owner(), req.repo(), req.prNumber()),
            req,
            session.id);
    List<ReviewResponse> priorAiResponses = earlier.rounds().responses();
    var priorRoundHeads = earlier.rounds().heads();
    var hasContext = earlier.hasContext();
    var inlineComments = earlier.inlineComments().comments();
    // A run of this pull request that stood down for this head (#806) left its verified findings
    // behind; the pipeline adds them to this round's own (#1411). The superseded session itself
    // enters history as SUPERSEDED (#1372) and never enters the persisted completed-round queries
    // (#624), so this is the only way back in.
    var carried =
        carryover.take(req.scope(), req.owner(), req.repo(), req.prNumber(), req.commitSha());
    // #1319: which files changed since the head each earlier round reviewed: from the stored
    // finding rows' blob SHAs first, else compared on first use.
    var rounds = new RoundFileChanges.Rounds(priorRoundHeads, priorAiResponses.size());
    var roundChanges =
        findingStates.roundChanges(
            req,
            rounds.heads().size() == rounds.count() ? priorRoundHeads : List.of(),
            files,
            RoundFileChanges.of(prClient, auth, req.owner(), req.repo(), req.commitSha(), rounds));
    Supplier<DiffLineResolver> lineResolverSupplier =
        memoize(
            () ->
                new DiffLineResolver(patchesByFile, changedPaths, headFiles, roundChanges)
                    .withoutTextOf(withheld.namesAmong(reviewableFiles)));
    // The round this review reports on is the newest prior round that actually raised findings: a
    // round that legitimately found nothing exposes no ids, and treating it as "the previous round"
    // dropped the still-open finding out of the prompt and out of every id-keyed consumer (#455).
    // Everything derived from it — the rendered context, the id space, the raw JSON the supersede
    // pass re-reads — is taken from that one round, so the three cannot drift apart. When no round
    // raised anything there is nothing to skip past, and the newest round keeps both roles exactly
    // as before.
    var previousRoundIndex = FollowUpAnalyzer.previousRoundIndex(priorAiResponses);
    String previousAiResponseJson = earlier.storedJson(previousRoundIndex);
    List<ReviewResponse> olderAiResponses =
        previousRoundIndex + 1 < priorAiResponses.size()
            ? priorAiResponses.subList(previousRoundIndex + 1, priorAiResponses.size())
            : List.of();
    // The PR conversation carries the only escape hatch a thread-less finding has: an
    // "@thrillhousebot resolved" comment naming it (#548). Fetched on the same gate as the inline
    // comments — a first review has no prior finding to clear, so it never pays for the call — and
    // paginated, with the read ceiling disclosed rather than silently truncating the conversation.
    List<GitHubCommentClient.IssueComment> conversationComments =
        hasContext
            ? fetchConversationComments(auth, req.owner(), req.repo(), req.prNumber())
            : List.of();
    // Who among the comment authors really holds write access, asked once here where the
    // installation is known: every clear, decline and reply check below and in the verdict reads
    // this set, and an author GitHub did not confirm is not a maintainer.
    var verifiedWriters =
        hasContext
            ? verifiedWritersResolver.resolve(
                req.installationId(), req.owner(), req.repo(), inlineComments, conversationComments)
            : VerifiedWriters.none();
    List<ReviewResponse.Finding> previousFindingsSource =
        FollowUpAnalyzer.effectivePreviousFindings(priorAiResponses);
    // The review-body fallback is for sessions carrying no readable AI response at all. Once any
    // prior round parsed, the bot's own review prose must never stand in for structured findings.
    boolean previousResponsePersisted =
        priorAiResponses.stream().anyMatch(FollowUpAnalyzer::isPersistedResponse);
    // Findings a round newer than the effective previous round already closed are settled: not
    // re-shown to the model as still open, and never re-superseded downstream (#470).
    var settledPreviousIds = FollowUpAnalyzer.settledPreviousIds(priorAiResponses);
    // Findings the rounds before the effective one left open are listed too, or a round after one
    // that raised something new is shown them as never reported and raises them again (#939).
    List<ReviewResponse.Finding> openEarlier = List.of();
    var answeredEarlier = earlier.withUnrecorded(olderAiResponses);
    var earlierListed = "";
    if (!answeredEarlier.isEmpty()) {
      // #1319: an older round's open finding whose file changed since is numbered for a status;
      // the unnumbered list keeps the rest. #1701: so is one whose quoted claim the PR text the
      // review call is given no longer holds, read here from the same title and description.
      var listing =
          FollowUpAnalyzer.priorListing(
              priorAiResponses,
              lineResolverSupplier,
              inlineComments,
              botIdentity,
              verifiedWriters,
              PromptSections.prContext(req.prTitle(), req.prDescription()));
      var listed =
          Collections.newSetFromMap(new IdentityHashMap<ReviewResponse.Finding, Boolean>());
      listed.addAll(listing.findings());
      openEarlier =
          FollowUpAnalyzer.openEarlierRoundFindings(
                  priorAiResponses,
                  lineResolverSupplier.get(),
                  VerdictBuilder.renameTargets(files),
                  inlineComments,
                  botIdentity)
              .stream()
              .filter(finding -> !listed.contains(finding))
              .toList();
      earlierListed = FollowUpAnalyzer.formatEarlierListed(listing, withheld::refuses);
      // A numbered finding is reported on: the answered list must not also say not to report it.
      answeredEarlier = FollowUpAnalyzer.withoutNumbered(answeredEarlier, listing);
    }
    String previousFindings =
        hasContext
            ? followUpAnalyzer.buildPreviousFindingsContext(
                    previousFindingsSource,
                    previousResponsePersisted,
                    // #1959: a review body names no file for each of its lines, so it is not
                    // offered in place of stored findings beside a file whose content is withheld.
                    withheld.originals().isEmpty() ? priorReviews : List.of(),
                    new FollowUpAnalyzer.ReplyThreads(
                        inlineComments, botIdentity, verifiedWriters, withheld::refuses),
                    answeredEarlier,
                    settledPreviousIds,
                    openEarlier)
                + earlierListed
            : "";

    var instructions =
        withheldGlobs.instructions(
            instructionsResolver.resolve(
                req.owner(), req.repo(), req.defaultBranch(), req.installationId()));

    var repoLabels = labeler.fetchExistingLabels(auth, req.owner(), req.repo());
    var projectStack = withheldGlobs.projectStack(resolveProjectStack(req));
    var linkedIssuesContext =
        bugFixContextResolver.loadLinkedIssueContext(
            auth, req.owner(), req.repo(), req.prDescription());
    // #108: the keys a withheld settings file names are still looked up, by name only, and no
    // file on either list is read for their definitions.
    var configKeyContext =
        resolveConfigKeyContext(
            auth,
            req,
            withheld.withKeyNames(reviewableFiles),
            path -> ignoreGlobs.matches(path) || withheld.refuses(path));
    // Reuses the repo settings and the post-ignore file list already computed above: the coverage
    // artifact name comes from the same single read, and an ignored file is never reported as
    // under-tested. The section goes to the prompt; a refusal goes to the summary's scope note.
    var patchCoverage = patchCoverageResolver.resolve(auth, req, repoSettings, reviewableFiles);

    return warnWhenPriorRoundsUnreadable(
        req,
        ReviewContext.builder(files, lineResolverSupplier)
            .diff(diffResult.text())
            .baseComparison(baseComparisonResult.text())
            .omittedFiles(omittedFiles)
            .priorReviews(priorReviews)
            .priorReviewsRead(listedReviews.isPresent())
            .priorAiResponseJsons(earlier.jsons())
            .priorAiResponses(priorAiResponses)
            .roundId(session.id)
            .priorRoundIds(earlier.rounds().ids())
            .openFindingsUnread(earlier.openFindingsUnread(isFirstVisibleReview))
            .heldUntilPush(earlier.heldUntilPush())
            .firstVisibleReview(isFirstVisibleReview)
            .hasContext(hasContext)
            .previousAiResponseJson(previousAiResponseJson)
            .inlineComments(inlineComments)
            .previousFindings(previousFindings)
            .instructions(instructions)
            .pathInstructions(pathInstructions)
            .repoLabels(repoLabels)
            .projectStack(projectStack)
            .linkedIssuesContext(linkedIssuesContext)
            .configKeyContext(configKeyContext)
            .patchCoverage(patchCoverage.section())
            .reviewableFiles(reviewableFiles)
            .prTotals(prTotals)
            .conversationComments(conversationComments)
            .unmatchedIgnoreGlobs(unmatchedIgnoreGlobs)
            .carried(carried)
            .coverageArtifactRefusal(patchCoverage.artifactRefusal())
            .previousRoundHeadUnchanged(
                headUnchanged(
                    previousRoundHeadSha(
                        priorRoundHeads, earlier.jsons().size(), previousRoundIndex),
                    req.commitSha()))
            .verifiedWriters(verifiedWriters)
            .priorRoundStarts(earlier.rounds().starts())
            .priorRoundHeads(priorRoundHeads)
            .raisedAgain(earlier.raisedAgain())
            .raisedHeads(earlier.raisedHeads())
            .raisedBefore(earlier.raisedBefore())
            .priorRoundEnds(earlier.rounds().ends())
            .firstClosedOn(earlier.firstClosedOn())
            .openBefore(earlier.openBefore())
            .declinedBefore(earlier.declinedBefore())
            .repoSettings(repoSettings)
            .inlineCommentsComplete(earlier.inlineComments().complete())
            .repositoryListing(repositoryListing)
            .withheld(withheld.scanning(reviewableFiles))
            .build());
  }

  /**
   * Which of the repository's own ignore globs matched no file in this repository (#481, #1580).
   * Compares against the pull request's files first so reviews where every declared glob already
   * matched a changed file make no repository-tree request. A leftover glob that does not compile
   * is always reported, with no tree needed (#1660). The other leftovers are checked against the
   * repository tree at the PR head commit, listed only when one is left; when the tree cannot be
   * read or GitHub truncated it, they are omitted rather than falsely flagged as dead.
   */
  private static List<String> unmatchedIgnoreGlobs(
      ReviewOrchestrator.ReviewRequest req,
      CitedLocationResolver.RepositoryListing repositoryListing,
      List<String> declaredGlobs,
      List<String> changedPaths) {
    var unmatchedInPr = ReviewDiffFormatter.unmatchedPatterns(declaredGlobs, changedPaths);
    return ReviewDiffFormatter.unmatchedInRepository(
        unmatchedInPr,
        () -> {
          var repository = repositoryListing.paths();
          if (repository.isPresent() && repository.get().truncated()) {
            Log.infof(
                "Tree listing for %s/%s at %s was truncated by GitHub; leaving the globs that"
                    + " compile out of the unmatched ignore-glob note",
                req.owner(), req.repo(), req.commitSha());
          }
          return repository;
        });
  }

  /**
   * {@code ctx}, after a warning when a stored earlier round of the pull request could not be read
   * and no round has been held for it ({@link ReviewContext#priorRoundsUnreadable()}). A round that
   * finds nothing then does not approve, and the log is where an operator learns which pull
   * request's stored results went bad.
   */
  private static ReviewContext warnWhenPriorRoundsUnreadable(
      ReviewOrchestrator.ReviewRequest req, ReviewContext ctx) {
    if (!ctx.openFindingsUnread() && ctx.priorRoundsUnreadable()) {
      var readable =
          ctx.priorAiResponses().stream().filter(FollowUpAnalyzer::isPersistedResponse).count();
      Log.warnf(
          "A stored earlier review round of %s/%s #%d could not be read (%d of %d could) and no"
              + " round has been held for it yet — this round will not approve",
          req.owner(), req.repo(), req.prNumber(), readable, ctx.priorAiResponses().size());
    }
    return ctx;
  }

  /**
   * The head commit the round this review reports on reviewed, or {@code null} when it cannot be
   * established. {@code commitShas} comes from the same completed-session history, in the same
   * newest-first order, as the prior responses, so the effective previous round's index names its
   * session; a history of a different length (a round completed between the two reads) cannot be
   * aligned and yields {@code null}.
   */
  static String previousRoundHeadSha(
      List<String> commitShas, int roundCount, int previousRoundIndex) {
    if (commitShas.size() != roundCount || previousRoundIndex >= commitShas.size()) {
      return null;
    }
    return commitShas.get(previousRoundIndex);
  }

  /** Whether two head SHAs are known and name the same commit. */
  static boolean headUnchanged(String previousHead, String currentHead) {
    return previousHead != null
        && currentHead != null
        && !currentHead.isBlank()
        && previousHead.equalsIgnoreCase(currentHead);
  }

  /** Thread-safe memoizing supplier — the resolver is built at most once per review context. */
  static <T> Supplier<T> memoize(Supplier<T> delegate) {
    return new Supplier<>() {
      private final Object lock = new Object();
      private boolean initialized;
      private T value;

      @Override
      public T get() {
        synchronized (lock) {
          if (!initialized) {
            value = delegate.get();
            initialized = true;
          }
          return value;
        }
      }
    };
  }

  /**
   * Reads what the request does not carry of its pull request. A manual /review arrives from an
   * issue_comment webhook, which carries no head, base or title: they are read so the check run
   * gets a valid head_sha (GitHub rejects blank with 422). A review a limit held back names its
   * head and carries no description ({@link DeferredReviews}): its title, description and base are
   * read, and the head it names is kept, so it is still the review of that commit and stands down
   * like any other when the head has moved.
   */
  ReviewOrchestrator.ReviewRequest resolveMissingPrDetails(
      String auth, ReviewOrchestrator.ReviewRequest req) {
    var namesHead = req.commitSha() != null && !req.commitSha().isBlank();
    if (namesHead && req.prDescription() != null) {
      return req;
    }
    var pr = prClient.getPullRequest(auth, ACCEPT, req.owner(), req.repo(), req.prNumber());
    return req.toBuilder()
        .commitSha(namesHead ? req.commitSha() : headOf(pr))
        .prTitle(pr.title() != null ? pr.title() : req.prTitle())
        .prDescription(pr.body() != null ? pr.body() : "")
        .baseSha(pr.base() != null ? pr.base().sha() : "")
        .baseRef(pr.base() != null ? pr.base().ref() : "")
        .build();
  }

  private static String headOf(GitHubPullRequestClient.PullRequestDetails pr) {
    return pr.head() != null ? pr.head().sha() : "";
  }

  /**
   * The repository's own structured settings from {@code .github/thrillhousebot.yml}, read once per
   * review and used for both the effective ignore set (deployment-wide globs ∪ the repository's
   * own, strictly additive) and its path-scoped review rules. Every failure mode (feature off, file
   * absent, YAML malformed, glob invalid) collapses back to {@link RepoSettings#EMPTY} — the global
   * ignore list and the global instructions alone — rather than failing the review.
   */
  RepoSettings resolveRepoSettings(ReviewOrchestrator.ReviewRequest req) {
    return SoftLoaders.repoSettings(
        repoSettingsResolver,
        req.owner(),
        req.repo(),
        req.defaultBranch(),
        req.installationId(),
        "review");
  }

  /**
   * Definition sites for the config keys the PR's documentation/config files name, read at the PR
   * head so a key added by this same PR resolves. The head SHA is always known here: {@link
   * #fetchPrTotalsForReview} has already rejected a request whose SHA is null or no longer current
   * before any context is loaded, so a fallback to the default branch could never run and is not
   * kept (#483). Best-effort enrichment like the project stack: a failure degrades to no extra
   * context, never a failed review.
   *
   * @param skipped the review's effective ignore set and its withheld files, applied to the
   *     candidate definition files the resolver walks — which come from the repository tree, not
   *     the diff — so a config file under an ignored path is neither fetched nor rendered (#483)
   */
  String resolveConfigKeyContext(
      String auth,
      ReviewOrchestrator.ReviewRequest req,
      List<GitHubPullRequestClient.FileDiff> reviewableFiles,
      Predicate<String> skipped) {
    try {
      return configKeyContextResolver.resolve(
          auth, req.owner(), req.repo(), req.commitSha(), reviewableFiles, skipped);
    } catch (RuntimeException e) {
      Log.warn("Config-key context resolution failed, continuing without it", e);
      return "";
    }
  }

  /** Stack context is best-effort enrichment — its failure must never fail the review. */
  String resolveProjectStack(ReviewOrchestrator.ReviewRequest req) {
    return SoftLoaders.projectStack(
        projectStackResolver,
        req.owner(),
        req.repo(),
        req.defaultBranch(),
        req.installationId(),
        "review");
  }

  List<GitHubPullRequestClient.FileDiff> fetchPrFiles(
      String auth, String owner, String repo, int prNumber) {
    return prClient.getPullRequestFiles(auth, ACCEPT, owner, repo, prNumber);
  }

  /**
   * GitHub's authoritative PR-level file/line totals ({@code changed_files}/{@code
   * additions}/{@code deletions} on the pulls endpoint), or {@code null} when they can't be read.
   * The summary reports these rather than the ignore-glob-filtered diff counts, which undercount
   * whenever a changed file is dropped by the ignore-glob. Best-effort: a fetch failure returns
   * {@code null} so the summary falls back to the diff-derived counts rather than failing the
   * review.
   */
  PrTotals fetchPrTotals(String auth, String owner, String repo, int prNumber) {
    try {
      var pr = prClient.getPullRequest(auth, ACCEPT, owner, repo, prNumber);
      return new PrTotals(pr.changedFiles(), pr.additions(), pr.deletions());
    } catch (RuntimeException e) {
      Log.warn("Failed to fetch PR totals; summary will fall back to diff-derived counts", e);
      return null;
    }
  }

  /**
   * The PR's head SHA as GitHub reports it right now — a fresh read, taken just before the run
   * posts, so a head that moved during the minutes-long model call is caught (#704). Goes through
   * {@link GitHubPullRequestClient#getPullRequest}, so a credential that expired mid-run is healed
   * the same way every other late read is (#626/#693). Fail-open: a failed or headless read returns
   * empty, and the caller posts rather than losing a finished review to this guard.
   */
  Optional<String> currentHeadSha(String auth, ReviewOrchestrator.ReviewRequest req) {
    try {
      var pr = prClient.getPullRequest(auth, ACCEPT, req.owner(), req.repo(), req.prNumber());
      return Optional.ofNullable(pr)
          .map(GitHubPullRequestClient.PullRequestDetails::head)
          .map(GitHubPullRequestClient.Ref::sha)
          .filter(sha -> !sha.isBlank());
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Could not re-read the head of %s/%s #%d before posting — posting against the reviewed"
              + " sha",
          req.owner(),
          req.repo(),
          req.prNumber());
      return Optional.empty();
    }
  }

  /**
   * Reads totals after the file list and rejects a review whose webhook SHA is no longer current.
   * The files endpoint is keyed only by PR number, so without this check a force-push can pair the
   * old request SHA with the new revision's files.
   */
  private PrTotals fetchPrTotalsForReview(String auth, ReviewOrchestrator.ReviewRequest req) {
    try {
      var pr = prClient.getPullRequest(auth, ACCEPT, req.owner(), req.repo(), req.prNumber());
      var currentHead = pr != null && pr.head() != null ? pr.head().sha() : null;
      if (currentHead == null
          || req.commitSha() == null
          || !currentHead.equalsIgnoreCase(req.commitSha())) {
        throw new StaleReviewException(req.commitSha(), currentHead);
      }
      return new PrTotals(pr.changedFiles(), pr.additions(), pr.deletions());
    } catch (StaleReviewException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IllegalStateException(
          "Unable to confirm the current PR head; refusing to review potentially mixed revisions",
          e);
    }
  }

  /**
   * Whether {@code failure} is a {@link StaleReviewException} whose pull request head moved
   * (#1372).
   */
  public static boolean isHeadMoved(Throwable failure) {
    return headMovedException(failure).isPresent();
  }

  /**
   * Returns the {@link StaleReviewException} cause when {@code failure} indicates the pull request
   * head moved while loading (#1412, #1372).
   */
  static Optional<StaleReviewException> headMovedException(Throwable failure) {
    return Throwables.findCause(failure, StaleReviewException.class)
        .filter(StaleReviewException::headMoved);
  }

  static final class StaleReviewException extends RuntimeException {
    private final String expectedHead;
    private final String currentHead;

    StaleReviewException(String expectedHead, String currentHead) {
      super(
          "PR head changed while loading review context (expected "
              + expectedHead
              + ", current "
              + currentHead
              + "); refusing to review mixed revisions");
      this.expectedHead = expectedHead;
      this.currentHead = currentHead;
    }

    /**
     * Whether both heads are known and differ: a push superseded the request, and the dispatcher
     * queues a review of the new head (#1412). A head that could not be read, or a request with no
     * sha, is not a supersede.
     */
    boolean headMoved() {
      return expectedHead != null
          && !expectedHead.isBlank()
          && currentHead != null
          && !currentHead.isBlank()
          && !currentHead.equalsIgnoreCase(expectedHead);
    }

    /** The pull request head read while loading, or {@code null} when it could not be read. */
    String currentHead() {
      return currentHead;
    }
  }

  ReviewDiffFormatter.FormattedDiff buildBaseComparisonWithStats(
      String auth, String owner, String repo, String base, String head) {
    return buildBaseComparisonWithStats(auth, owner, repo, base, head, true);
  }

  /**
   * @param applyLineBudget when false (token-budgeted reviews), include every patched file; the
   *     planner counts the text in shared overhead instead of dropping files here by line count
   */
  ReviewDiffFormatter.FormattedDiff buildBaseComparisonWithStats(
      String auth, String owner, String repo, String base, String head, boolean applyLineBudget) {
    return buildBaseComparisonWithStats(
        auth,
        new Comparison(owner, repo, base, head, applyLineBudget),
        diffFormatter.ignoreGlobs(List.of()),
        diffFormatter.withheld(RepoSettings.EMPTY));
  }

  /** The two commits a base comparison is made of, and whether its text is cut to the line cap. */
  record Comparison(String owner, String repo, String base, String head, boolean applyLineBudget) {}

  /**
   * @param ignoreGlobs the review's effective ignore set (global ∪ per-repo), so the base
   *     comparison hides exactly what the PR diff hides
   * @param withheld the review's withheld list, applied to the compared files as to the changed
   *     ones before they are rendered (#1959)
   */
  ReviewDiffFormatter.FormattedDiff buildBaseComparisonWithStats(
      String auth,
      Comparison compared,
      ReviewDiffFormatter.IgnoreGlobs ignoreGlobs,
      WithheldFiles.Globs withheld) {
    var base = compared.base();
    var head = compared.head();
    if (base == null || head == null || base.length() < 7 || head.length() < 7) {
      return new ReviewDiffFormatter.FormattedDiff(
          "(regression comparison unavailable — refs too short)", 0);
    }
    try {
      var comparison =
          prClient.compareCommits(auth, ACCEPT, compared.owner(), compared.repo(), base, head);
      var screened =
          new GitHubPullRequestClient.CompareResponse(
              comparison.totalCommits(),
              withheld.screen(comparison.files()).files(),
              comparison.status());
      return diffFormatter.buildBaseComparisonWithStats(
          screened, base, head, compared.applyLineBudget(), ignoreGlobs);
    } catch (RuntimeException e) {
      Log.warn("Failed to fetch base comparison, continuing without regression context", e);
      return new ReviewDiffFormatter.FormattedDiff("(regression comparison unavailable)", 0);
    }
  }

  /**
   * The pull request's reviews, oldest first, or nothing when they could not be listed. A pull
   * request with no review yet lists as empty without failing, so a failure here is never the
   * ordinary first review: it is logged at warn with what the round loses, because the publisher
   * takes the approvals it dismisses from this one listing ({@code ApprovalWithdrawals.afterRound})
   * and an empty one dismisses nothing. A review is also what tells when a finding with no thread
   * appeared ({@link PostedOutput}), so a {@code resolved} comment that names one waits for a round
   * that can read them (#1897). {@link ReviewListing} reads them: the newest ones when there are
   * more than it lists, with the bot's own older approvals in front.
   */
  Optional<List<GitHubReviewClient.ReviewResponse>> fetchPriorReviews(
      String auth, String owner, String repo, int prNumber) {
    List<GitHubReviewClient.ReviewResponse> reviews;
    try {
      reviews = reviewListing.list(auth, owner, repo, prNumber);
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Could not list the reviews on %s/%s #%d, continuing as if it had none: the bot's earlier"
              + " approvals could not be checked, so a round that does not approve dismisses none"
              + " of them, a stranded pending review is not cleared, and a resolved comment on the"
              + " conversation may not close its finding until a review can list them",
          owner,
          repo,
          prNumber);
      return Optional.empty();
    }
    return Optional.of(reviews);
  }

  /**
   * Whether the bot has already posted its PR summary comment on this PR. Used to suppress a
   * duplicate summary on a re-review when a prior round left a summary comment but no review (e.g.
   * a first round held back only by pending CI). Best-effort: on a fetch failure it returns {@code
   * false}, falling back to the review-based signal rather than blocking the summary.
   */
  public boolean botSummaryCommentExists(String auth, String owner, String repo, int prNumber) {
    for (var comment : fetchIssueComments(auth, owner, repo, prNumber)) {
      var user = comment.user();
      var body = comment.body();
      if (user != null && botIdentity.matches(user.login()) && isBotSummaryComment(body)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether an issue-comment body is the bot's PR summary: one whose first line is the summary
   * marker ({@link PrSummaryGenerator#SUMMARY_MARKER}, #868), where every summary since has it, the
   * branded one with the mascot heading included, so that heading needs no check of its own, or,
   * for a summary posted before the marker existed, one whose first line of text is exactly the
   * summary heading. That heading may follow the notices such a summary opened with, which are
   * quoted lines ({@link ReviewResult#truncationNotice(int)}), so a starts-with-heading check alone
   * would miss an already-posted summary on a large PR and re-post it on every re-review.
   *
   * <p>Neither counts further down: a comment of the bot's that quotes the marker or the heading,
   * in a reply or in a block of code, is not the summary.
   */
  static boolean isBotSummaryComment(String body) {
    if (body == null) {
      return false;
    }
    var lines = body.lines().map(String::strip).toList();
    return (!lines.isEmpty() && lines.get(0).equals(PrSummaryGenerator.SUMMARY_MARKER))
        || lines.stream()
            .filter(line -> !line.isEmpty() && !line.startsWith(">"))
            .findFirst()
            .filter(PrSummaryGenerator.SUMMARY_HEADING::equals)
            .isPresent();
  }

  List<GitHubCommentClient.IssueComment> fetchIssueComments(
      String auth, String owner, String repo, int prNumber) {
    try {
      // listComments paginates internally and always returns a non-null list (empty when none).
      return commentClient.listComments(auth, ACCEPT, owner, repo, prNumber);
    } catch (RuntimeException e) {
      Log.debug("Could not fetch PR issue comments (continuing as if none exist)", e);
      return List.of();
    }
  }

  /**
   * Hard ceiling on how much of a PR conversation one review reads: {@link
   * GitHubCommentClient#MAX_COMMENT_PAGES} pages of {@link GitHubCommentClient#COMMENTS_PER_PAGE}.
   * The walk is deliberately bounded rather than unbounded — a runaway thread must not turn one
   * review into hundreds of API calls — so the bound is named here, disclosed in the log, and
   * documented in the README next to the directive it limits.
   */
  static final int MAX_CONVERSATION_COMMENTS =
      GitHubCommentClient.COMMENTS_PER_PAGE * GitHubCommentClient.MAX_COMMENT_PAGES;

  /**
   * Whether a conversation walk stopped at {@link #MAX_CONVERSATION_COMMENTS} rather than at the
   * end of the thread. GitHub serves issue comments oldest first and offers no reverse order on
   * this endpoint, so a capped walk keeps the <em>oldest</em> window and drops the newest — exactly
   * where a freshly written clear directive lives. Reaching the ceiling therefore has to be said
   * out loud instead of silently reading a partial conversation.
   */
  static boolean conversationWalkCapped(List<GitHubCommentClient.IssueComment> comments) {
    return comments.size() >= MAX_CONVERSATION_COMMENTS;
  }

  /**
   * The PR conversation the clear-directive scan reads (#548), oldest first. Same paginated fetch
   * as everywhere else, plus the ceiling disclosure: past it the newest comments are unread, so a
   * directive among them cannot clear a finding and the operator is told why rather than watching
   * the feature quietly do nothing.
   *
   * <p>{@link #botSummaryCommentExists} deliberately keeps the plain fetch: the summary is posted
   * on the first round, so it lives in the oldest window a capped walk retains.
   */
  List<GitHubCommentClient.IssueComment> fetchConversationComments(
      String auth, String owner, String repo, int prNumber) {
    var comments = fetchIssueComments(auth, owner, repo, prNumber);
    if (conversationWalkCapped(comments)) {
      Log.warnf(
          "PR conversation on %s/%s #%d hit the %d-comment read ceiling (%d pages of %d): comments"
              + " newer than that were not read, so an \"@thrillhousebot resolved\" directive among"
              + " them cannot clear a finding this round",
          owner,
          repo,
          prNumber,
          MAX_CONVERSATION_COMMENTS,
          GitHubCommentClient.MAX_COMMENT_PAGES,
          GitHubCommentClient.COMMENTS_PER_PAGE);
    }
    return comments;
  }

  /** The inline comments one read returns at most: the client stops at this many. */
  static final int MAX_INLINE_COMMENTS =
      GitHubReviewClient.COMMENTS_PER_PAGE * GitHubReviewClient.MAX_COMMENT_PAGES;

  /**
   * The pull request's inline comments, and whether the read is known to hold all of them. A read
   * that failed is handed back as one that failed ({@link InlineComments#UNREAD}), never as a pull
   * request with no comments: a round goes on without thread context, but nothing may conclude from
   * it that a finding has no thread. A read that returned as many comments as the client walks at
   * most may have left some out, so it is not complete either.
   */
  InlineComments fetchPullRequestComments(String auth, String owner, String repo, int prNumber) {
    try {
      // The client walks every page and never returns null.
      var comments = reviewClient.listPullRequestComments(auth, ACCEPT, owner, repo, prNumber);
      if (comments.size() >= MAX_INLINE_COMMENTS) {
        Log.warnf(
            "Inline comments on %s/%s #%d hit the %d-comment read ceiling: a finding's thread"
                + " that is not among them is treated as unknown, not as missing",
            owner, repo, prNumber, MAX_INLINE_COMMENTS);
      }
      return new InlineComments(comments, comments.size() < MAX_INLINE_COMMENTS);
    } catch (RuntimeException e) {
      Log.warn("Failed to fetch PR inline comments, continuing without thread context", e);
      return InlineComments.UNREAD;
    }
  }
}
