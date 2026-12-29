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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.CreatePullRequestCommentRequest;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/**
 * A finding's thread is found again by the key in its marker. The publisher writes that key from
 * the finding it posts, and a later round computes it from the finding the round stored, so the two
 * must be the same finding: were a title rewritten between storing and posting, every rule that
 * asks whether a finding has a thread would read a posted finding as having none.
 *
 * <p>The round trip here is the real one: the response as the pipeline stores it ({@link
 * PromptLabelScrubber#scrub(ReviewResponse)}), the result as the publisher scrubs it again before
 * posting ({@link PromptLabelScrubber#scrub(ReviewResult)}), the comment as the publisher formats
 * it, and the lookup the follow-up rules use.
 */
class ThreadKeyRoundTripTest {

  private static final String FILE = "src/Example.java";
  private static final String PATCH = "@@ -1,3 +1,3 @@\n-old\n+new\n context\n";
  private static final BotIdentity BOT = BotIdentity.of("thrillhousebot[bot]");
  private static final GitHubReviewClient.ReviewResponse.User BOT_USER =
      new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]");

  private GitHubReviewClient reviewClient;
  private ReviewPublisher publisher;

  @BeforeEach
  void setUp() {
    reviewClient = mock(GitHubReviewClient.class);
    var config = mock(ThrillhouseConfig.class);
    var reviewConfig = mock(ThrillhouseConfig.ReviewConfig.class);
    when(config.review()).thenReturn(reviewConfig);
    when(reviewConfig.maxReviewComments()).thenReturn(10);
    var githubConfig = mock(ThrillhouseConfig.GitHubConfig.class);
    when(config.github()).thenReturn(githubConfig);
    when(githubConfig.writeRetryBudget()).thenReturn(Duration.ofHours(1));
    when(reviewClient.createPullRequestComment(any(), any(), any(), any(), eq(8), any()))
        .thenReturn(new GitHubReviewClient.PullRequestCommentResponse(1L, "c", "f", 1));
    publisher =
        new ReviewPublisher(
            reviewClient,
            mock(GitHubCommentClient.class),
            mock(ReviewThreadService.class),
            new SuggestionFormatter(),
            mock(FollowUpAnalyzer.class),
            mock(PrLabeler.class),
            config,
            BOT,
            new PendingReviewGuard(),
            new StrandedThreads(reviewClient, BOT, new WithdrawalTiming()));
  }

  /** The round as the pipeline stores it. */
  private static ReviewResponse stored(String title, String description) {
    return stored(title, description, 2);
  }

  private static ReviewResponse stored(String title, String description, int line) {
    return PromptLabelScrubber.scrub(
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("high")
                        .confidence("high")
                        .file(FILE)
                        .line(line)
                        .title(title)
                        .description(description)
                        .build()))
            .build());
  }

  /** The comment the publisher posts for the stored round's one finding. */
  private GitHubReviewClient.PullRequestComment published(ReviewResponse stored) {
    var result =
        PromptLabelScrubber.scrub(
            ReviewResult.builder(
                    stored.findings().stream().map(Finding::fromAiResponse).toList(),
                    ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
                .highCount(1)
                .highestRisk(RiskLevel.HIGH)
                .firstReview(true)
                .build());
    publisher.postInlineComments(
        new InlineFindingThreads.CommentTarget(
            "Bearer tok", "owner", "repo", 8, "sha", Optional.empty(), posted -> ""),
        result,
        new DiffLineResolver(Map.of(FILE, PATCH)));
    var comment = ArgumentCaptor.forClass(CreatePullRequestCommentRequest.class);
    verify(reviewClient)
        .createPullRequestComment(any(), any(), any(), any(), eq(8), comment.capture());
    return GitHubReviewClient.PullRequestComment.builder(77L)
        .path(FILE)
        .body(comment.getValue().body())
        .user(BOT_USER)
        .build();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Plain title",
        "The provided materials show the limit is never enforced",
        "The withheld list hides the file that G1 names",
        "G2: the review material says src/main/Example.java drops the check",
        "Uses `backticks`, <b>markup</b>, **bold**, _underscores_ and a | pipe",
        "Mentions @someone, #123 and https://example.test/a?b=c",
        "  padded title  ",
        "Unicode — naïve façade, “quoted”",
        "Secret-like value q7JdAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA in the title"
      })
  void theThreadAFindingIsPostedOnIsFoundFromTheFindingTheRoundStored(String title) {
    var stored = stored(title, "The provided material shows it, per G1 and the withheld paths.");
    var finding = stored.findings().get(0);

    var comment = published(stored);

    assertEquals(
        Optional.of(
            SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title())),
        SuggestionFormatter.parseFindingKey(comment.body()),
        comment.body());
    var threads = new FollowUpAnalyzer.Threads(List.of(comment), BOT, f -> false);
    assertTrue(threads.posted(finding, 1), comment.body());
    // The key decides, whatever position the finding is stored at in a later round.
    assertTrue(threads.posted(finding, 5), comment.body());
  }

  /** The set above is not vacuous: the stored title is not always the one the model wrote. */
  @Test
  void aTitleNamingThePromptsOwnLabelsIsStoredRewritten() {
    var title = "The provided materials show the limit is never enforced";

    assertNotEquals(title, stored(title, "d").findings().get(0).title());
  }

  /**
   * The key is over the finding's own line, not the line GitHub anchors the comment on: a finding
   * whose line the diff does not hold is posted elsewhere and still found by its key.
   */
  @Test
  void aFindingPostedAwayFromItsOwnLineIsStillFoundByItsKey() {
    var stored = stored("Retry loop never backs off", "d", 400);
    var finding = stored.findings().get(0);

    var comment = published(stored);

    assertEquals(
        Optional.of(SuggestionFormatter.findingKey(FILE, 400, finding.title())),
        SuggestionFormatter.parseFindingKey(comment.body()),
        comment.body());
    assertTrue(new FollowUpAnalyzer.Threads(List.of(comment), BOT, f -> false).posted(finding, 1));
  }

  /**
   * The title scan is for comments posted before markers existed. A comment that carries a marker
   * is the thread of the finding its marker names: another finding on the same file whose title the
   * comment happens to hold has no thread of its own, and is not read as posted there.
   */
  @Test
  void aFindingWithNoThreadIsNotReadAsPostedOnAnotherFindingsThreadOfTheSameTitle() {
    var stored = stored("Retry loop never backs off", "d");
    var comment = published(stored);
    var sameTitleElsewhere =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file(FILE)
            .line(40)
            .title("Retry loop never backs off")
            .description("d")
            .build();
    var threads = new FollowUpAnalyzer.Threads(List.of(comment), BOT, f -> false);

    assertTrue(threads.posted(stored.findings().get(0), 1));
    assertFalse(threads.posted(sameTitleElsewhere, 2));
    // A comment from before markers existed is still found by its title.
    var preMarker =
        GitHubReviewClient.PullRequestComment.builder(78L)
            .path(FILE)
            .body("**Retry loop never backs off**\n\nd")
            .user(BOT_USER)
            .build();
    var beforeMarkers = new FollowUpAnalyzer.Threads(List.of(preMarker), BOT, f -> false);
    assertTrue(beforeMarkers.posted(sameTitleElsewhere, 2));
    assertFalse(beforeMarkers.posted(stored("Another title", "d").findings().get(0), 1));
    // With no comments read, nothing counts as posted.
    assertFalse(new FollowUpAnalyzer.Threads(null, BOT, f -> false).posted(sameTitleElsewhere, 2));
  }
}
