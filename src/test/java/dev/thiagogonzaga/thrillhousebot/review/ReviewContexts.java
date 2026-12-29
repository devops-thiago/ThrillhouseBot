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
    var settings = ctx.repoSettings();
    return ctx.toBuilder()
        .repoSettings(
            new RepoSettings(
                settings.ignoredFiles(),
                settings.pathInstructions(),
                settings.coverageArtifact(),
                settings.checkFailOn(),
                settings.source(),
                language))
        .build();
  }

  /**
   * {@code ctx} with its inline comments as {@code read} holds them: a read that failed ({@link
   * InlineComments#UNREAD}) or one that stopped at the page limit is not complete.
   */
  static ReviewContextLoader.ReviewContext withInlineCommentsRead(
      ReviewContextLoader.ReviewContext ctx, InlineComments read) {
    return ReviewContextLoader.ReviewContext.builder(ctx.files(), ctx.lineResolverSupplier())
        .diff(ctx.diff())
        .baseComparison(ctx.baseComparison())
        .omittedFiles(ctx.omittedFiles())
        .priorReviews(ctx.priorReviews())
        .priorAiResponseJsons(ctx.priorAiResponseJsons())
        .priorAiResponses(ctx.priorAiResponses())
        .firstVisibleReview(ctx.isFirstVisibleReview())
        .hasContext(ctx.hasContext())
        .previousAiResponseJson(ctx.previousAiResponseJson())
        .inlineComments(read.comments())
        .previousFindings(ctx.previousFindings())
        .instructions(ctx.instructions())
        .pathInstructions(ctx.pathInstructions())
        .repoLabels(ctx.repoLabels())
        .projectStack(ctx.projectStack())
        .linkedIssuesContext(ctx.linkedIssuesContext())
        .configKeyContext(ctx.configKeyContext())
        .patchCoverage(ctx.patchCoverage())
        .reviewableFiles(ctx.reviewableFiles())
        .prTotals(ctx.prTotals())
        .conversationComments(ctx.conversationComments())
        .unmatchedIgnoreGlobs(ctx.unmatchedIgnoreGlobs())
        .carried(ctx.carried())
        .coverageArtifactRefusal(ctx.coverageArtifactRefusal())
        .previousRoundHeadUnchanged(ctx.previousRoundHeadUnchanged())
        .verifiedWriters(ctx.verifiedWriters())
        .priorRoundStarts(ctx.priorRoundStarts())
        .repoSettings(ctx.repoSettings())
        .inlineCommentsComplete(read.complete())
        .repositoryListing(ctx.repositoryListing())
        .build();
  }

  /** A first-round context with no files, in {@code language}. */
  static ReviewContextLoader.ReviewContext empty(String language) {
    return ReviewContextLoader.ReviewContext.builder(
            List.of(), () -> new DiffLineResolver(Map.of()))
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .verifiedWriters(KnownWriters.ALL)
        .repoSettings(new RepoSettings(List.of(), List.of(), "", null, "none", language))
        .build();
  }
}
