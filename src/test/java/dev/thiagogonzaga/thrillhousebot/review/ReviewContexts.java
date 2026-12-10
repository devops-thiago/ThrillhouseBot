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

import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettings;
import java.util.List;
import java.util.Map;

/** Review contexts for tests that need a review language other than the default English. */
final class ReviewContexts {

  private ReviewContexts() {}

  /** {@code ctx} with its review language set to {@code language}. */
  static ReviewContextLoader.ReviewContext inLanguage(
      ReviewContextLoader.ReviewContext ctx, String language) {
    return ctx.withReviewLanguage(language);
  }

  /**
   * {@code ctx} with its inline comments as {@code read} holds them: a read that failed ({@link
   * InlineComments#UNREAD}) or one that stopped at the page limit is not complete.
   */
  static ReviewContextLoader.ReviewContext withInlineCommentsRead(
      ReviewContextLoader.ReviewContext ctx, InlineComments read) {
    return new ReviewContextLoader.ReviewContext(
        ctx.files(),
        ctx.diff(),
        ctx.baseComparison(),
        ctx.omittedFiles(),
        ctx.priorReviews(),
        ctx.priorAiResponseJsons(),
        ctx.priorAiResponses(),
        ctx.isFirstVisibleReview(),
        ctx.hasContext(),
        ctx.previousAiResponseJson(),
        read.comments(),
        ctx.previousFindings(),
        ctx.instructions(),
        ctx.pathInstructions(),
        ctx.repoLabels(),
        ctx.projectStack(),
        ctx.linkedIssuesContext(),
        ctx.configKeyContext(),
        ctx.patchCoverage(),
        ctx.reviewableFiles(),
        ctx.lineResolverSupplier(),
        ctx.prTotals(),
        ctx.conversationComments(),
        ctx.unmatchedIgnoreGlobs(),
        ctx.carried(),
        ctx.coverageArtifactRefusal(),
        ctx.previousRoundHeadUnchanged(),
        ctx.verifiedWriters(),
        ctx.priorRoundStarts(),
        ctx.repoSettings(),
        read.complete(),
        ctx.repositoryListing());
  }

  /** A first-round context with no files, in {@code language}. */
  static ReviewContextLoader.ReviewContext empty(String language) {
    return new ReviewContextLoader.ReviewContext(
        List.of(),
        "",
        "",
        0,
        List.of(),
        List.of(),
        List.of(),
        true,
        false,
        null,
        List.of(),
        "",
        new InstructionsResolver.ResolvedInstructions("", ""),
        PathScopedInstructions.NONE,
        List.of(),
        "",
        "",
        "",
        "",
        List.of(),
        () -> new DiffLineResolver(Map.of()),
        null,
        List.of(),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE,
        "",
        false,
        KnownWriters.ALL,
        List.of(),
        new RepoSettings(List.of(), List.of(), "", null, "none", language),
        true,
        CitedLocationResolver.RepositoryListing.NONE);
  }
}
