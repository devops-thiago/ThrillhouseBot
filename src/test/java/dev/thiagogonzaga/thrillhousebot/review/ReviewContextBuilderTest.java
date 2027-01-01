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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubLabelClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettings;
import dev.thiagogonzaga.thrillhousebot.review.ReviewContextLoader.ReviewContext;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class ReviewContextBuilderTest {

  private static final Supplier<DiffLineResolver> RESOLVER = () -> new DiffLineResolver(Map.of());

  private static FileDiff file(String name) {
    return FileDiff.builder(name)
        .status("modified")
        .additions(1)
        .changes(1)
        .patch("@@ -1 +1 @@\n+int x = 1;")
        .build();
  }

  @Test
  void aBuiltContextStartsAsAPullRequestWithNoEarlierRound() {
    var files = List.of(file("a.java"));

    var built = ReviewContext.builder(files, RESOLVER).build();

    assertEquals(
        new ReviewContext(
            files,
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
            InstructionsResolver.ResolvedInstructions.EMPTY,
            PathScopedInstructions.NONE,
            List.of(),
            "",
            "",
            "",
            "",
            files,
            RESOLVER,
            null,
            List.of(),
            List.of(),
            SupersededFindingsCarryover.Carried.NONE,
            "",
            false,
            VerifiedWriters.none(),
            List.of(),
            RepoSettings.EMPTY,
            true,
            CitedLocationResolver.RepositoryListing.NONE,
            true,
            null,
            List.of(),
            false,
            false,
            Map.of(),
            List.of(),
            Map.of(),
            Map.of(),
            List.of(),
            Map.of(),
            Set.of(),
            Set.of(),
            // Read as no withheld file, like the builder's default.
            null),
        built);
  }

  @Test
  void everyFileIsReviewableUntilTheReviewableOnesAreGiven() {
    var files = List.of(file("a.java"), file("package-lock.json"));
    var reviewable = List.of(files.getFirst());

    assertEquals(files, ReviewContext.builder(files, RESOLVER).build().reviewableFiles());
    assertEquals(
        reviewable,
        ReviewContext.builder(files, RESOLVER)
            .reviewableFiles(reviewable)
            .build()
            .reviewableFiles());
  }

  @Test
  void aCopyThroughTheBuilderKeepsEveryComponent() throws ReflectiveOperationException {
    var user = new GitHubReviewClient.ReviewResponse.User("alice");
    var files = List.of(file("a.java"), file("b.java"));
    var original =
        new ReviewContext(
            files,
            "diff",
            "base",
            2,
            List.of(
                GitHubReviewClient.ReviewResponse.builder(1)
                    .body("body")
                    .state("COMMENTED")
                    .commitId("sha")
                    .user(user)
                    .nodeId("n")
                    .build()),
            List.of("{}"),
            List.of(ReviewResponse.builder().build()),
            false,
            true,
            "{}",
            List.of(
                GitHubReviewClient.PullRequestComment.builder(2)
                    .path("a.java")
                    .body("reply")
                    .user(user)
                    .authorAssociation("MEMBER")
                    .line(1)
                    .originalLine(1)
                    .originalCommitId("sha")
                    .build()),
            "1. A finding",
            new InstructionsResolver.ResolvedInstructions("Follow style.", ".github/bot.md"),
            new PathScopedInstructions(
                List.of(
                    new PathScopedInstructions.AppliedScope(
                        "src/**", "Check nulls.", List.of("a.java"))),
                ".github/thrillhousebot.yml"),
            List.of(new GitHubLabelClient.Label("bug", "A bug", "ff0000")),
            "stack",
            "issue",
            "keys",
            "coverage",
            List.of(files.getFirst()),
            RESOLVER,
            new ReviewContextLoader.PrTotals(2, 3, 4),
            List.of(
                new GitHubCommentClient.IssueComment(
                    3, "done", user, "MEMBER", "2026-01-01", "done")),
            List.of("docs/**"),
            new SupersededFindingsCarryover.Carried(
                List.of(), new SupersededFindingsCarryover.NotGot()),
            "refused",
            true,
            VerifiedWriters.of(List.of("alice")),
            List.of(Instant.EPOCH),
            new RepoSettings(List.of("docs/**"), List.of(), "coverage", "any", "repo", "pt-BR"),
            false,
            CitedLocationResolver.RepositoryListing.of(null, "auth", "owner", "repo", "sha"),
            false,
            7L,
            Collections.singletonList(null),
            true,
            true,
            Map.of("key", Instant.EPOCH),
            List.of("head"),
            Map.of("key", "head"),
            Map.of("key", Instant.EPOCH),
            List.of(Instant.EPOCH),
            Map.of("key", "head"),
            Set.of("key"),
            Set.of("declined"),
            new ReviewDiffFormatter(List.of(), 0, List.of("a.java"))
                .withheld(RepoSettings.EMPTY)
                .screen(files));

    var copy = original.toBuilder().build();

    // A component is proven copied only when it differs here from the builder's default, so a
    // component added to the record must be given such a value in this test.
    var defaults = ReviewContext.builder(List.of(), () -> new DiffLineResolver(Map.of())).build();
    for (var component : ReviewContext.class.getRecordComponents()) {
      var accessor = component.getAccessor();
      assertEquals(accessor.invoke(original), accessor.invoke(copy), component.getName());
      assertNotEquals(
          accessor.invoke(defaults),
          accessor.invoke(original),
          component.getName() + " is at its default, so the copy is not checked for it");
    }
  }

  @Test
  void aCopyChangesOnlyWhatItSets() {
    var original =
        ReviewContext.builder(List.of(file("a.java")), RESOLVER)
            .diff("diff")
            .previousRoundHeadUnchanged(true)
            .build();

    var copy = original.toBuilder().patchCoverage("coverage").build();

    assertEquals("coverage", copy.patchCoverage());
    assertEquals("diff", copy.diff());
    assertTrue(copy.previousRoundHeadUnchanged());
  }

  @Test
  void namingTheVerifiedWritersKeepsTheRestOfTheContext() {
    var original = ReviewContext.builder(List.of(file("a.java")), RESOLVER).diff("diff").build();
    var writers = VerifiedWriters.of(List.of("alice"));

    var named = original.withVerifiedWriters(writers);

    assertSame(writers, named.verifiedWriters());
    assertEquals(original, named.toBuilder().verifiedWriters(original.verifiedWriters()).build());
  }

  @Test
  void settingTheReviewLanguageKeepsTheOtherRepositorySettings() {
    var settings = new RepoSettings(List.of("docs/**"), List.of(), "coverage", "any", "repo", null);
    var original =
        ReviewContext.builder(List.of(file("a.java")), RESOLVER).repoSettings(settings).build();

    var translated = ReviewContexts.inLanguage(original, "pt-BR");

    assertEquals("pt-BR", translated.reviewLanguage());
    assertEquals(
        new RepoSettings(List.of("docs/**"), List.of(), "coverage", "any", "repo", "pt-BR"),
        translated.repoSettings());
    assertEquals("", original.reviewLanguage());
  }

  @Test
  void aBuilderTakesNoContextWithoutFilesOrALineResolver() {
    List<FileDiff> files = List.of();
    var builder = ReviewContext.builder(files, RESOLVER);

    assertThrows(NullPointerException.class, () -> ReviewContext.builder(null, RESOLVER));
    assertThrows(NullPointerException.class, () -> ReviewContext.builder(files, null));
    assertThrows(NullPointerException.class, () -> builder.lineResolverSupplier(null));
    assertFalse(builder.build().hasContext());
  }
}
