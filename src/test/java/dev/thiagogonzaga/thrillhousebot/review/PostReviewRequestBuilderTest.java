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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.review.ReviewPublisher.PostReviewRequest;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class PostReviewRequestBuilderTest {

  private static final ReviewResult RESULT =
      ReviewResult.builder(List.of(), ReviewResult.Verdict.of(null)).build();

  private static final DiffLineResolver RESOLVER = new DiffLineResolver(Map.of());

  private static final Function<Finding, String> BASIS = finding -> "basis";

  private static final Function<Finding, String> PROVENANCE = finding -> "provenance";

  private static PostReviewRequest.Builder required(String owner, String repo, int prNumber) {
    return PostReviewRequest.builder(owner, repo, prNumber)
        .auth("auth")
        .commitSha("sha")
        .result(RESULT)
        .lineResolver(RESOLVER);
  }

  /** A request with every component away from the value the builder starts it at. */
  private static PostReviewRequest full() {
    return new PostReviewRequest(
        "auth",
        "owner",
        "repo",
        7,
        "sha",
        RESULT,
        RESOLVER,
        true,
        List.of(
            ReviewResponse.Finding.builder()
                .risk("high")
                .file("f")
                .line(1)
                .title("t")
                .description("d")
                .build()),
        "delta",
        List.of(
            GitHubReviewClient.ReviewResponse.builder(1L)
                .body("")
                .state("APPROVED")
                .commitId("sha")
                .build()),
        BASIS,
        true,
        InlineComments.UNREAD,
        PROVENANCE,
        false,
        true);
  }

  @Test
  void aBuiltRequestStartsWithNothingMoreToReportThanThePullRequestAndItsRound() {
    var built = required("owner", "repo", 7).build();

    assertEquals(
        new PostReviewRequest(
            "auth",
            "owner",
            "repo",
            7,
            "sha",
            RESULT,
            RESOLVER,
            false,
            List.of(),
            "",
            List.of(),
            InlineFindingThreads.NO_BASIS,
            false,
            InlineComments.NONE,
            InlineFindingThreads.NO_PROVENANCE,
            true,
            false),
        built);
  }

  @Test
  void theTwoFunctionsAndTheTwoFlagsAreEachSetOnTheirOwnComponent() {
    var built =
        required("owner", "repo", 7)
            .basis(BASIS)
            .provenance(PROVENANCE)
            .summaryPosted(true)
            .build();

    assertSame(BASIS, built.basis());
    assertSame(PROVENANCE, built.provenance());
    assertEquals(true, built.summaryPosted());
    assertEquals(false, built.summaryListsDoubleCheck());
  }

  @Test
  void aRequestWithoutItsTokenHeadResultOrResolverIsRefused() {
    var nothingSet = PostReviewRequest.builder("owner", "repo", 7);
    var noToken = required("owner", "repo", 7).auth(null);
    var noHead = required("owner", "repo", 7).commitSha(null);
    var noResult = required("owner", "repo", 7).result(null);
    var noResolver = required("owner", "repo", 7).lineResolver(null);

    assertThrows(IllegalStateException.class, nothingSet::build);
    assertThrows(IllegalStateException.class, noToken::build);
    assertThrows(IllegalStateException.class, noHead::build);
    assertThrows(IllegalStateException.class, noResult::build);
    assertThrows(IllegalStateException.class, noResolver::build);
  }

  @Test
  void aComponentSetToNullBuildsAsTheRecordReadsIt() {
    var built =
        required("owner", "repo", 7)
            .followUpDeltaSection(null)
            .priorReviews(null)
            .basis(null)
            .provenance(null)
            .build();

    assertEquals(required("owner", "repo", 7).build(), built);
  }

  @Test
  void aCopyThroughTheBuilderKeepsEveryComponent() throws ReflectiveOperationException {
    var original = full();

    assertEquals(original, original.toBuilder().build());
    // The equality above proves a component is copied only when it differs from the builder's
    // default here. A component added to the record must be given such a value in full().
    var defaults =
        PostReviewRequest.builder("o", "r", 1)
            .auth("other")
            .commitSha("other")
            .result(
                ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
                    .summaryMarkdown("other")
                    .build())
            .lineResolver(new DiffLineResolver(Map.of()))
            .build();
    for (var component : PostReviewRequest.class.getRecordComponents()) {
      assertNotEquals(
          component.getAccessor().invoke(defaults),
          component.getAccessor().invoke(original),
          component.getName() + " is at its default, so the copy is not checked for it");
    }
  }
}
