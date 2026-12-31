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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.CommentBodyLimit;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLException;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.opentest4j.AssertionFailedError;

/** #1434: inline threads attach to one pending review and submit once. */
class BatchedInlineReviewTest {

  private static final String FILE = "src/Main.java";
  private static final String PATCH = "@@ -1,3 +1,3 @@\n-old\n+new\n+next\n";
  private static final String NODE_ID = "PRR_99";

  private GitHubReviewClient reviewClient;
  private ReviewThreadService threadService;
  private ReviewPublisher publisher;
  private ThrillhouseConfig config;
  private ThrillhouseConfig.ReviewConfig reviewConfig;
  private SuggestionFormatter suggestionFormatter;
  private PendingReviewGuard guard;
  private GitHubCommentClient commentClient;

  /** The waits asked of the publisher's timing, which never sleeps here (#1767). */
  private final List<Duration> waits = new ArrayList<>();

  private final WithdrawalTiming timing =
      new WithdrawalTiming() {
        @Override
        public boolean pause(Duration delay) {
          waits.add(delay);
          return true;
        }
      };

  @BeforeEach
  void setUp() {
    reviewClient = mock(GitHubReviewClient.class);
    threadService = mock(ReviewThreadService.class);
    config = mock(ThrillhouseConfig.class);
    reviewConfig = mock(ThrillhouseConfig.ReviewConfig.class);
    when(config.review()).thenReturn(reviewConfig);
    when(reviewConfig.maxReviewComments()).thenReturn(10);
    when(reviewConfig.batchedInlineReviewEnabled()).thenReturn(true);
    var githubConfig = mock(ThrillhouseConfig.GitHubConfig.class);
    when(config.github()).thenReturn(githubConfig);
    when(githubConfig.writeRetryBudget()).thenReturn(Duration.ofHours(1));
    when(reviewClient.createPendingReview(any(), any(), any(), any(), anyInt(), any()))
        .thenReturn(
            GitHubReviewClient.ReviewResponse.builder(99L)
                .body("")
                .state("PENDING")
                .commitId("sha")
                .nodeId(NODE_ID)
                .build());
    when(reviewClient.createPullRequestComment(any(), any(), any(), any(), anyInt(), any()))
        .thenReturn(new GitHubReviewClient.PullRequestCommentResponse(1L, "c", FILE, 1));
    when(reviewClient.submitReview(any(), any(), any(), any(), anyInt(), anyLong(), any()))
        .thenReturn(
            GitHubReviewClient.ReviewResponse.builder(99L)
                .body("body")
                .state("COMMENTED")
                .commitId("sha")
                .build());
    when(reviewClient.createReview(any(), any(), any(), any(), anyInt(), any()))
        .thenReturn(
            GitHubReviewClient.ReviewResponse.builder(1L)
                .body("")
                .state("COMMENTED")
                .commitId("sha")
                .build());
    when(threadService.addPendingReviewThread(any(), any(), any(), anyInt(), any(), any()))
        .thenReturn("PRRT_1");
    suggestionFormatter = mock(SuggestionFormatter.class);
    when(suggestionFormatter.formatReviewComment(any(), anyBoolean(), anyInt()))
        .thenReturn("finding");
    guard = new PendingReviewGuard(Duration.ofMillis(10));
    commentClient = mock(GitHubCommentClient.class);
    publisher = publisher(config);
  }

  private ReviewPublisher publisher(ThrillhouseConfig publisherConfig) {
    return new ReviewPublisher(
        reviewClient,
        commentClient,
        threadService,
        suggestionFormatter,
        mock(FollowUpAnalyzer.class),
        mock(PrLabeler.class),
        publisherConfig,
        BotIdentity.of("thrillhousebot[bot]"),
        guard,
        new StrandedThreads(reviewClient, BotIdentity.of("thrillhousebot[bot]"), timing));
  }

  private static Finding finding(int line, String title) {
    return new Finding(RiskLevel.HIGH, FILE, line, title, "desc", null, null);
  }

  private static ReviewResult result(ReviewState state, Finding... findings) {
    return ReviewResult.builder(List.of(findings), ReviewResult.Verdict.of(state))
        .highCount(findings.length)
        .highestRisk(RiskLevel.HIGH)
        .firstReview(true)
        .build();
  }

  private void post(ReviewResult result) {
    publisher.postReview(
        "Bearer tok", "owner", "repo", 7, "sha", result, new DiffLineResolver(Map.of(FILE, PATCH)));
  }

  private String fallbackReviewBody() {
    var review = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewClient).createReview(any(), any(), any(), any(), eq(7), review.capture());
    return review.getValue().body();
  }

  private static GitHubGraphQLException graphQLRefusal(String json) throws Exception {
    return GitHubGraphQLException.from(TestMappers.strict().readTree(json));
  }

  @Test
  void batchedRoundDisabledPostsEachCommentOnItsOwn() {
    when(reviewConfig.batchedInlineReviewEnabled()).thenReturn(false);

    post(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")));

    verify(reviewClient, never()).createPendingReview(any(), any(), any(), any(), anyInt(), any());
    verify(reviewClient, never())
        .submitReview(any(), any(), any(), any(), anyInt(), anyLong(), any());
    verify(reviewClient).createPullRequestComment(any(), any(), any(), any(), eq(7), any());
    verify(threadService, never())
        .addPendingReviewThread(any(), any(), any(), anyInt(), any(), any());
  }

  @Test
  void batchedRoundAttachesEachThreadToThePendingReviewThroughGraphQL() {
    post(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug"), finding(2, "Other")));

    var comment = ArgumentCaptor.forClass(GitHubReviewClient.CreatePullRequestCommentRequest.class);
    verify(threadService, times(2))
        .addPendingReviewThread(
            eq("Bearer tok"), eq("owner"), eq("repo"), eq(7), eq(NODE_ID), comment.capture());
    assertEquals(FILE, comment.getAllValues().get(0).path());
    assertEquals(1, comment.getAllValues().get(0).line());
    assertEquals("RIGHT", comment.getAllValues().get(0).side());
    verify(reviewClient, never())
        .createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
    verify(reviewClient).submitReview(any(), any(), any(), any(), eq(7), eq(99L), any());
  }

  @Test
  void withoutAPendingReviewInlineCommentsGoOverRest() {
    publisher.postInlineComments(
        new InlineFindingThreads.CommentTarget(
            "Bearer tok", "owner", "repo", 7, "sha", Optional.empty()),
        result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")),
        new DiffLineResolver(Map.of(FILE, PATCH)));

    verify(reviewClient).createPullRequestComment(any(), any(), any(), any(), eq(7), any());
    verify(threadService, never())
        .addPendingReviewThread(any(), any(), any(), anyInt(), any(), any());
  }

  @Test
  void batchedCommentRoundOpensByStatingNothingBlocks() {
    post(result(ReviewState.COMMENT, finding(1, "Bug")));

    var submit = ArgumentCaptor.forClass(GitHubReviewClient.SubmitReviewRequest.class);
    verify(reviewClient).submitReview(any(), any(), any(), any(), eq(7), eq(99L), submit.capture());
    assertEquals(VerdictDigest.nothingBlocks(false), submit.getValue().body());
    assertEquals("COMMENT", submit.getValue().event());
  }

  @Test
  void batchedChangeRequestNamesWhatBlocks() {
    post(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")));

    var submit = ArgumentCaptor.forClass(GitHubReviewClient.SubmitReviewRequest.class);
    verify(reviewClient).submitReview(any(), any(), any(), any(), eq(7), eq(99L), submit.capture());
    assertEquals("REQUEST_CHANGES", submit.getValue().event());
    assertTrue(
        submit.getValue().body().contains("**Changes requested: 1 finding blocks this merge.**"),
        submit.getValue().body());
    verify(reviewClient, never()).createReview(any(), any(), any(), any(), anyInt(), any());
  }

  private static GitHubReviewClient.ReviewResponse priorReview(String state, String login) {
    return GitHubReviewClient.ReviewResponse.builder(1L)
        .body("")
        .state(state)
        .commitId("old")
        .user(login == null ? null : new GitHubReviewClient.ReviewResponse.User(login))
        .build();
  }

  private String commentRoundBodyAfter(GitHubReviewClient.ReviewResponse... priorReviews) {
    return roundBodyAfter(ReviewState.COMMENT, priorReviews);
  }

  private String roundBodyAfter(
      ReviewState state, GitHubReviewClient.ReviewResponse... priorReviews) {
    publisher.postReview(
        ReviewPublisher.PostReviewRequest.builder("owner", "repo", 7)
            .auth("Bearer tok")
            .commitSha("sha")
            .result(result(state, finding(1, "Bug")))
            .lineResolver(new DiffLineResolver(Map.of(FILE, PATCH)))
            .priorReviews(List.of(priorReviews))
            .build());
    var submit = ArgumentCaptor.forClass(GitHubReviewClient.SubmitReviewRequest.class);
    verify(reviewClient).submitReview(any(), any(), any(), any(), eq(7), eq(99L), submit.capture());
    return submit.getValue().body();
  }

  @Test
  void aCommentRoundUnderAStandingChangeRequestSaysItStillStands() {
    var body =
        commentRoundBodyAfter(
            priorReview("CHANGES_REQUESTED", "thrillhousebot[bot]"),
            priorReview("COMMENTED", "thrillhousebot[bot]"),
            priorReview("APPROVED", "someone-else"),
            priorReview("APPROVED", null));

    assertEquals(VerdictDigest.nothingBlocks(true), body);
  }

  @Test
  void anApprovalAfterTheChangeRequestEndsIt() {
    var body =
        commentRoundBodyAfter(
            priorReview("CHANGES_REQUESTED", "thrillhousebot[bot]"),
            priorReview("APPROVED", "thrillhousebot[bot]"));

    assertEquals(VerdictDigest.nothingBlocks(false), body);
  }

  @Test
  void aDismissedApprovalAfterTheChangeRequestDoesNotBringItBack() {
    var body =
        commentRoundBodyAfter(
            priorReview("CHANGES_REQUESTED", "thrillhousebot[bot]"),
            priorReview("DISMISSED", "thrillhousebot[bot]"));

    assertEquals(VerdictDigest.nothingBlocks(false), body);
  }

  @Test
  void anApprovingRoundDoesNotSayTheEarlierChangeRequestStays() {
    var body =
        roundBodyAfter(
            ReviewState.APPROVE, priorReview("CHANGES_REQUESTED", "thrillhousebot[bot]"));

    assertEquals(VerdictDigest.nothingBlocks(false), body);
  }

  @Test
  void aChangeRequestFoldsTheListingsThatBlockNothing() {
    var doubtful =
        new Finding(RiskLevel.LOW, Confidence.LOW, FILE, 2, "Maybe a leak", "desc", null, null);

    post(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug"), doubtful));

    var submit = ArgumentCaptor.forClass(GitHubReviewClient.SubmitReviewRequest.class);
    verify(reviewClient).submitReview(any(), any(), any(), any(), eq(7), eq(99L), submit.capture());
    var body = submit.getValue().body();
    assertTrue(body.contains("**Changes requested: 1 finding blocks this merge.**"), body);
    assertTrue(
        body.contains("<summary>Not blocking: 1 finding without an inline thread</summary>"), body);
    assertTrue(body.indexOf("blocks this merge") < body.indexOf("Maybe a leak"), body);
  }

  @Test
  void batchedRoundSubmitsPendingAfterAssemblingFollowUpBodySections() {
    var declineNote =
        RebuttalContradiction.NOTE_LEAD_IN
            + " the reply's premise does not refute the finding. Reply again to keep the"
            + " decline.";
    var delta = "**Previous findings resolved:** 1\n\n- Closed: `src/Old.java:1`";
    var result =
        ReviewResult.builder(
                List.of(finding(1, "Bug")), ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .highCount(1)
            .highestRisk(RiskLevel.HIGH)
            .firstReview(true)
            .previousStatuses(
                List.of(new ReviewResult.PreviousFindingStatus(1, "unresolved", declineNote)))
            .build();
    publisher.postReview(
        ReviewPublisher.PostReviewRequest.builder("owner", "repo", 7)
            .auth("Bearer tok")
            .commitSha("sha")
            .result(result)
            .lineResolver(new DiffLineResolver(Map.of(FILE, PATCH)))
            .followUpDeltaSection(delta)
            .build());

    var submit = ArgumentCaptor.forClass(GitHubReviewClient.SubmitReviewRequest.class);
    verify(reviewClient).submitReview(any(), any(), any(), any(), eq(7), eq(99L), submit.capture());
    var body = submit.getValue().body();
    assertTrue(body.contains(RebuttalContradiction.NOTE_LEAD_IN), body);
    assertTrue(body.contains("Previous findings resolved"), body);
  }

  @Test
  void eachThreadCarriesItsBasisUnderTheDescription() {
    var inDiff = finding(2, "Inline");
    var outsideDiff = finding(999, "On the file");

    publisher.postReview(
        ReviewPublisher.PostReviewRequest.builder("owner", "repo", 7)
            .auth("Bearer tok")
            .commitSha("sha")
            .result(result(ReviewState.REQUEST_CHANGES, inDiff, outsideDiff))
            .lineResolver(new DiffLineResolver(Map.of(FILE, PATCH)))
            .basis(f -> "**Basis**\n- " + f.title())
            .build());

    var formatted = ArgumentCaptor.forClass(Finding.class);
    verify(suggestionFormatter, atLeast(2))
        .formatReviewComment(formatted.capture(), anyBoolean(), anyInt());
    for (var title : List.of("Inline", "On the file")) {
      assertTrue(
          formatted.getAllValues().stream()
              .anyMatch(
                  f ->
                      f.title().equals(title)
                          && f.description().endsWith("\n\n**Basis**\n- " + title)),
          title);
    }
  }

  @Test
  void batchedRoundOpensPendingWhenALaterFindingPostsInline() {
    var listed =
        new Finding(RiskLevel.MEDIUM, Confidence.LOW, FILE, 1, "Listed", "desc", null, null);

    post(result(ReviewState.REQUEST_CHANGES, listed, finding(2, "Inline")));

    verify(reviewClient).createPendingReview(any(), any(), any(), any(), eq(7), eq("sha"));
  }

  @Test
  void batchedRoundDoesNotOpenPendingWhenEveryFindingIsListedOnly() {
    var listed = new Finding(RiskLevel.MEDIUM, Confidence.LOW, FILE, 1, "Bug", "desc", null, null);

    post(result(ReviewState.COMMENT, listed));

    verify(reviewClient, never()).createPendingReview(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void batchedRoundSkipsPendingWhenNoFindingIsOnAChangedFile() {
    var outside = new Finding(RiskLevel.HIGH, "src/Other.java", 1, "Bug", "desc", null, null);

    post(result(ReviewState.REQUEST_CHANGES, outside));

    verify(reviewClient, never()).createPendingReview(any(), any(), any(), any(), anyInt(), any());
    verify(reviewClient).createReview(any(), any(), any(), any(), eq(7), any());
  }

  @Test
  void batchedRoundOpensPendingWhenAtLeastOneFindingIsOnAChangedFile() {
    var outside = new Finding(RiskLevel.HIGH, "src/Other.java", 1, "Outside", "desc", null, null);

    post(result(ReviewState.REQUEST_CHANGES, outside, finding(2, "Bug")));

    verify(reviewClient).createPendingReview(any(), any(), any(), any(), eq(7), eq("sha"));
    verify(reviewClient).submitReview(any(), any(), any(), any(), eq(7), eq(99L), any());
  }

  @Test
  void batchedRoundSkipsPendingWhenTheCommentCapIsZero() {
    when(reviewConfig.maxReviewComments()).thenReturn(0);

    post(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")));

    verify(reviewClient, never()).createPendingReview(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void batchedRoundWithNoThreadLandedDiscardsPendingAndPostsTheListing() throws Exception {
    when(threadService.addPendingReviewThread(any(), any(), any(), anyInt(), any(), any()))
        .thenThrow(graphQLRefusal("[{\"message\":\"path could not be resolved\"}]"));
    doThrow(new RuntimeException("delete failed"))
        .when(reviewClient)
        .deletePendingReview(any(), any(), any(), any(), anyInt(), anyLong());

    post(result(ReviewState.COMMENT, finding(1, "Bug")));

    verify(reviewClient).deletePendingReview(any(), any(), any(), any(), eq(7), eq(99L));
    verify(reviewClient, never())
        .submitReview(any(), any(), any(), any(), anyInt(), anyLong(), any());
    var body = fallbackReviewBody();
    assertTrue(body.contains("`src/Main.java:1`"), body);
    assertTrue(body.contains("path could not be resolved"), body);
  }

  @Test
  void aGraphQLRefusalOfTheSuggestionRetriesTheThreadWithoutIt() {
    var attempts = new AtomicInteger();
    when(threadService.addPendingReviewThread(any(), any(), any(), anyInt(), any(), any()))
        .thenAnswer(
            inv -> {
              if (attempts.incrementAndGet() == 1) {
                throw graphQLRefusal("[{\"message\":\"suggestion refused\"}]");
              }
              return "PRRT_1";
            });
    when(suggestionFormatter.formatReviewComment(any(), eq(true), anyInt())).thenReturn("with");
    var withSuggestion = new Finding(RiskLevel.HIGH, FILE, 1, "Bug", "desc", "new", "newer");

    post(result(ReviewState.REQUEST_CHANGES, withSuggestion));

    var comment = ArgumentCaptor.forClass(GitHubReviewClient.CreatePullRequestCommentRequest.class);
    verify(threadService, times(2))
        .addPendingReviewThread(any(), any(), any(), eq(7), eq(NODE_ID), comment.capture());
    assertEquals("with", comment.getAllValues().get(0).body());
    assertEquals("finding", comment.getAllValues().get(1).body());
    verify(reviewClient).submitReview(any(), any(), any(), any(), eq(7), eq(99L), any());
  }

  @Test
  void aGraphQLRefusalOfTheLineFilesTheThreadOnTheFile() throws Exception {
    var refusal = graphQLRefusal("[{\"message\":\"line could not be resolved\"}]");
    when(threadService.addPendingReviewThread(
            any(), any(), any(), anyInt(), any(), argThat(c -> !c.fileLevel())))
        .thenThrow(refusal);

    post(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")));

    verify(threadService)
        .addPendingReviewThread(
            any(),
            any(),
            any(),
            eq(7),
            eq(NODE_ID),
            argThat(c -> c.fileLevel() && c.line() == null));
    verify(reviewClient).submitReview(any(), any(), any(), any(), eq(7), eq(99L), any());
  }

  @Test
  void aThrottledGraphQLThreadTakesNoOtherRoute() throws Exception {
    when(threadService.addPendingReviewThread(any(), any(), any(), anyInt(), any(), any()))
        .thenThrow(graphQLRefusal("[{\"type\":\"RATE_LIMITED\",\"message\":\"slow down\"}]"));

    post(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")));

    verify(threadService).addPendingReviewThread(any(), any(), any(), anyInt(), any(), any());
    verify(reviewClient).deletePendingReview(any(), any(), any(), any(), eq(7), eq(99L));
    assertTrue(fallbackReviewBody().contains("rate limit"));
  }

  @Test
  void refusedSubmitDiscardsThePendingReviewThenListsEveryInlineFinding() {
    when(reviewClient.submitReview(any(), any(), any(), any(), anyInt(), anyLong(), any()))
        .thenThrow(new WebApplicationException(Response.status(422).build()));

    post(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug"), finding(2, "Other")));

    var order = inOrder(reviewClient);
    order.verify(reviewClient).deletePendingReview(any(), any(), any(), any(), eq(7), eq(99L));
    order.verify(reviewClient).createReview(any(), any(), any(), any(), eq(7), any());
    var body = fallbackReviewBody();
    assertTrue(body.contains("2 issue(s) whose inline threads were not published"), body);
    assertTrue(body.contains("**HIGH:** Bug (`src/Main.java:1`)"), body);
    assertTrue(body.contains("**HIGH:** Other (`src/Main.java:2`)"), body);
    assertFalse(body.contains("see inline comments"), body);
    verify(reviewClient, never()).getReview(any(), any(), any(), any(), anyInt(), anyLong());
  }

  @Test
  void refusedSubmitStillListsTheFindingsWhenThePendingDeleteFails() {
    when(reviewClient.submitReview(any(), any(), any(), any(), anyInt(), anyLong(), any()))
        .thenThrow(new WebApplicationException(Response.status(422).build()));
    doThrow(new RuntimeException("delete failed"))
        .when(reviewClient)
        .deletePendingReview(any(), any(), any(), any(), eq(7), eq(99L));

    post(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")));

    assertTrue(fallbackReviewBody().contains("`src/Main.java:1`"));
  }

  @Test
  void anAmbiguousSubmitFailureOnAStillPendingReviewDiscardsItAndListsTheFindings() {
    when(reviewClient.submitReview(any(), any(), any(), any(), anyInt(), anyLong(), any()))
        .thenThrow(new RuntimeException("timeout"));
    when(reviewClient.getReview(any(), any(), any(), any(), eq(7), eq(99L)))
        .thenReturn(
            GitHubReviewClient.ReviewResponse.builder(99L)
                .body("")
                .state("PENDING")
                .commitId("sha")
                .nodeId(NODE_ID)
                .build());

    post(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")));

    var order = inOrder(reviewClient);
    order.verify(reviewClient).deletePendingReview(any(), any(), any(), any(), eq(7), eq(99L));
    order.verify(reviewClient).createReview(any(), any(), any(), any(), eq(7), any());
    assertTrue(fallbackReviewBody().contains("**HIGH:** Bug (`src/Main.java:1`)"));
  }

  @Test
  void anAmbiguousSubmitFailureWhoseReviewReadHasNoBodyIsTreatedAsPending() {
    when(reviewClient.submitReview(any(), any(), any(), any(), anyInt(), anyLong(), any()))
        .thenThrow(new RuntimeException("timeout"));
    when(reviewClient.getReview(any(), any(), any(), any(), eq(7), eq(99L))).thenReturn(null);

    post(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")));

    verify(reviewClient).deletePendingReview(any(), any(), any(), any(), eq(7), eq(99L));
    assertTrue(fallbackReviewBody().contains("`src/Main.java:1`"));
  }

  @Test
  void anAmbiguousSubmitFailureAfterWhichTheReviewLandedIsASuccess() {
    when(reviewClient.submitReview(any(), any(), any(), any(), anyInt(), anyLong(), any()))
        .thenThrow(new WebApplicationException(Response.status(502).build()));
    when(reviewClient.getReview(any(), any(), any(), any(), eq(7), eq(99L)))
        .thenReturn(
            GitHubReviewClient.ReviewResponse.builder(99L)
                .body("")
                .state("CHANGES_REQUESTED")
                .commitId("sha")
                .nodeId(NODE_ID)
                .build());

    post(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")));

    verify(reviewClient, never())
        .deletePendingReview(any(), any(), any(), any(), anyInt(), anyLong());
    verify(reviewClient, never()).createReview(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void anAmbiguousSubmitFailureWhoseReviewCannotBeReadThrows() {
    when(reviewClient.submitReview(any(), any(), any(), any(), anyInt(), anyLong(), any()))
        .thenThrow(new RuntimeException("timeout"));
    when(reviewClient.getReview(any(), any(), any(), any(), eq(7), eq(99L)))
        .thenThrow(new RuntimeException("read timeout"));

    var round = result(ReviewState.REQUEST_CHANGES, finding(1, "Bug"));
    var failure = assertThrows(ReviewPostException.class, () -> post(round));

    assertEquals("timeout", failure.getCause().getMessage());
    assertEquals("read timeout", failure.getSuppressed()[0].getMessage());
    verify(reviewClient, never()).createReview(any(), any(), any(), any(), anyInt(), any());
    assertTrue(guard.awaitNoPendingReview("owner", "repo", 7), "the hold is released on a throw");
  }

  @Test
  void aRefusedPendingShellPostsInlineCommentsSeparately() {
    when(reviewClient.createPendingReview(any(), any(), any(), any(), anyInt(), any()))
        .thenThrow(new RuntimeException("422"));

    post(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")));

    verify(reviewClient).createPullRequestComment(any(), any(), any(), any(), eq(7), any());
    assertTrue(fallbackReviewBody().contains("Changes requested"));
    verify(reviewClient, never())
        .submitReview(any(), any(), any(), any(), anyInt(), anyLong(), any());
  }

  @Test
  void aPendingShellWithoutANodeIdIsDiscardedAndCommentsPostSeparately() {
    when(reviewClient.createPendingReview(any(), any(), any(), any(), anyInt(), any()))
        .thenReturn(
            GitHubReviewClient.ReviewResponse.builder(98L)
                .body("")
                .state("PENDING")
                .commitId("sha")
                .nodeId(" ")
                .build());

    post(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")));

    verify(reviewClient).deletePendingReview(any(), any(), any(), any(), eq(7), eq(98L));
    verify(reviewClient).createPullRequestComment(any(), any(), any(), any(), eq(7), any());
    verify(reviewClient, never())
        .submitReview(any(), any(), any(), any(), anyInt(), anyLong(), any());
  }

  @Test
  void aPendingShellWithANullNodeIdIsDiscarded() {
    when(reviewClient.createPendingReview(any(), any(), any(), any(), anyInt(), any()))
        .thenReturn(
            GitHubReviewClient.ReviewResponse.builder(98L)
                .body("")
                .state("PENDING")
                .commitId("sha")
                .build());

    post(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")));

    verify(reviewClient).deletePendingReview(any(), any(), any(), any(), eq(7), eq(98L));
  }

  @Test
  void thePendingWindowHoldsTheGuardUntilTheSubmit() {
    var heldWhileAttaching = new AtomicBoolean();
    when(threadService.addPendingReviewThread(any(), any(), any(), anyInt(), any(), any()))
        .thenAnswer(
            inv -> {
              heldWhileAttaching.set(!guard.awaitNoPendingReview("owner", "repo", 7));
              return "PRRT_1";
            });

    post(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")));

    assertTrue(heldWhileAttaching.get());
    assertTrue(guard.awaitNoPendingReview("owner", "repo", 7));
  }

  // #1434 review: the orchestrator's dismissal over the reviews it already listed is the only one.
  @Test
  void aStrandedBotPendingReviewIsDeletedBeforeANewOneOpensWithoutListingAgain() {
    var bot = new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]");
    var other = new GitHubReviewClient.ReviewResponse.User("someone");
    var priorReviews =
        List.of(
            GitHubReviewClient.ReviewResponse.builder(88L)
                .body("")
                .state("PENDING")
                .commitId("sha")
                .user(bot)
                .build(),
            GitHubReviewClient.ReviewResponse.builder(87L)
                .body("")
                .state("PENDING")
                .commitId("sha")
                .user(other)
                .build());

    publisher.dismissPendingBotReviews("Bearer tok", "owner", "repo", 7, priorReviews);
    publisher.postReview(
        ReviewPublisher.PostReviewRequest.builder("owner", "repo", 7)
            .auth("Bearer tok")
            .commitSha("sha")
            .result(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")))
            .lineResolver(new DiffLineResolver(Map.of(FILE, PATCH)))
            .priorReviews(priorReviews)
            .build());

    var order = inOrder(reviewClient);
    order.verify(reviewClient).deletePendingReview(any(), any(), any(), any(), eq(7), eq(88L));
    order.verify(reviewClient).createPendingReview(any(), any(), any(), any(), eq(7), eq("sha"));
    verify(reviewClient, never()).deletePendingReview(any(), any(), any(), any(), eq(7), eq(87L));
    verify(reviewClient, never())
        .listReviewsPage(anyString(), any(), any(), any(), anyInt(), anyInt(), anyInt());
    verify(reviewClient, never()).listReviews(any(), any(), any(), any(), anyInt());
  }

  // #1434 review: the listing the orchestrator dismisses from walks pages, so a stranded shell
  // past the first full page is still deleted.
  @Test
  void aStrandedBotPendingReviewPastTheFirstListedPageIsDeleted() {
    var bot = new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]");
    var other = new GitHubReviewClient.ReviewResponse.User("someone");
    var firstPage =
        LongStream.range(0, GitHubReviewClient.REVIEWS_PER_PAGE)
            .mapToObj(
                id ->
                    GitHubReviewClient.ReviewResponse.builder(id)
                        .body("")
                        .state("COMMENTED")
                        .commitId("sha")
                        .user(other)
                        .build())
            .toList();
    when(reviewClient.listReviews(any(), any(), any(), any(), anyInt())).thenCallRealMethod();
    when(reviewClient.listReviewsPage(
            any(), any(), any(), any(), eq(7), eq(GitHubReviewClient.REVIEWS_PER_PAGE), eq(1)))
        .thenReturn(firstPage);
    when(reviewClient.listReviewsPage(
            any(), any(), any(), any(), eq(7), eq(GitHubReviewClient.REVIEWS_PER_PAGE), eq(2)))
        .thenReturn(
            List.of(
                GitHubReviewClient.ReviewResponse.builder(230L)
                    .body("")
                    .state("PENDING")
                    .commitId("sha")
                    .user(bot)
                    .build()));
    var listed = reviewClient.listReviews("Bearer tok", "json", "owner", "repo", 7);

    publisher.dismissPendingBotReviews("Bearer tok", "owner", "repo", 7, listed);

    verify(reviewClient).deletePendingReview(any(), any(), any(), any(), eq(7), eq(230L));
    verify(reviewClient, times(1))
        .deletePendingReview(any(), any(), any(), any(), anyInt(), anyLong());
  }

  /**
   * A pull request with {@code others} reviews by someone else and one pending review of the bot's
   * at {@code pendingId}, as the REST listing pages it (oldest first, 100 a page) and as GraphQL
   * answers the bot's own reviews by state.
   */
  private ReviewListing listingOf(int others, long pendingId) throws Exception {
    var bot = new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]");
    var other = new GitHubReviewClient.ReviewResponse.User("someone");
    var reviews =
        new ArrayList<>(
            LongStream.rangeClosed(1, others)
                .mapToObj(
                    i ->
                        GitHubReviewClient.ReviewResponse.builder(i * 10)
                            .body("")
                            .state("COMMENTED")
                            .commitId("sha")
                            .user(other)
                            .build())
                .toList());
    reviews.add(
        GitHubReviewClient.ReviewResponse.builder(pendingId)
            .body("")
            .state("PENDING")
            .commitId("sha")
            .user(bot)
            .build());
    reviews.sort(Comparator.comparingLong(GitHubReviewClient.ReviewResponse::id));
    int perPage = GitHubReviewClient.REVIEWS_PER_PAGE;
    int last = (reviews.size() + perPage - 1) / perPage;
    when(reviewClient.listReviews(any(), any(), any(), any(), anyInt())).thenCallRealMethod();
    when(reviewClient.lastReviewPage(any(), any(), any(), any(), anyInt())).thenReturn(last);
    when(reviewClient.listReviewsPage(any(), any(), any(), any(), eq(7), eq(perPage), anyInt()))
        .thenAnswer(
            call -> {
              int page = call.getArgument(6);
              int from = Math.min(reviews.size(), (page - 1) * perPage);
              return List.copyOf(reviews.subList(from, Math.min(reviews.size(), from + perPage)));
            });
    var graphQL = mock(GitHubGraphQLClient.class);
    when(graphQL.execute(any(), any()))
        .thenReturn(
            TestMappers.strict()
                .readTree(
                    """
                    {"data":{"repository":{"pullRequest":{"reviews":{"nodes":[],"pageInfo":{"hasPreviousPage":false}},
                      "dismissed":{"nodes":[]},"pending":{"nodes":[
                        {"databaseId":%d,"fullDatabaseId":"%d","commit":{"oid":"sha"}}]}}}}}"""
                        .formatted(pendingId, pendingId)));
    return new ReviewListing(reviewClient, graphQL, BotIdentity.of("thrillhousebot[bot]"));
  }

  // #219 again: the pending review is found wherever it stands, however many reviews there are.
  @Test
  void aStrandedBotPendingReviewIsDeletedHoweverManyReviewsThePullRequestHas() throws Exception {
    for (int others : new int[] {150, 999, 1_000, 1_130, 4_000}) {
      // The oldest review, one in the middle, the newest.
      for (long pendingId : new long[] {5L, others * 5L + 5, others * 10L + 5}) {
        setUp();
        var listed = listingOf(others, pendingId).list("Bearer tok", "owner", "repo", 7);

        publisher.dismissPendingBotReviews("Bearer tok", "owner", "repo", 7, listed);

        var where = others + " reviews, pending review " + pendingId;
        verify(reviewClient, times(1).description(where))
            .deletePendingReview(any(), any(), any(), any(), eq(7), eq(pendingId));
        verify(reviewClient, times(1).description(where))
            .deletePendingReview(any(), any(), any(), any(), anyInt(), anyLong());
      }
    }
  }

  private static GitHubReviewClient.ReviewResponse pendingBy(long id, String login) {
    return GitHubReviewClient.ReviewResponse.builder(id)
        .body("")
        .state("PENDING")
        .commitId("sha")
        .user(new GitHubReviewClient.ReviewResponse.User(login))
        .build();
  }

  @Test
  void deletingAStrandedPendingReviewIsLoggedWhereAnOperatorSeesIt() {
    try (var log = CapturedLog.of(ReviewPublisher.class)) {
      publisher.dismissPendingBotReviews(
          "Bearer tok", "owner", "repo", 7, List.of(pendingBy(88L, "thrillhousebot[bot]")));

      var info = log.at(Level.INFO);
      assertEquals(1, info.size(), info.toString());
      assertTrue(info.getFirst().contains("88"), info.getFirst());
      assertTrue(info.getFirst().contains("owner"), info.getFirst());
      assertEquals(List.of(), log.at(Level.WARNING));
    }
  }

  @Test
  void aStrandedPendingReviewThatCannotBeDeletedIsAWarningThatNamesIt() {
    doThrow(new WebApplicationException(502))
        .when(reviewClient)
        .deletePendingReview(any(), any(), any(), any(), anyInt(), anyLong());

    try (var log = CapturedLog.of(ReviewPublisher.class)) {
      publisher.dismissPendingBotReviews(
          "Bearer tok", "owner", "repo", 7, List.of(pendingBy(88L, "thrillhousebot[bot]")));

      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      // Each of the two where the message puts it: the review, then the pull request.
      assertTrue(warnings.getFirst().contains("pending review 88 "), warnings.getFirst());
      assertTrue(warnings.getFirst().contains("on owner/repo #7 "), warnings.getFirst());
    }
  }

  @Test
  void aPendingReviewThatCannotBeDeletedDoesNotKeepTheNextOneFromBeingDeleted() {
    doThrow(new WebApplicationException(502))
        .when(reviewClient)
        .deletePendingReview(any(), any(), any(), any(), anyInt(), eq(88L));

    publisher.dismissPendingBotReviews(
        "Bearer tok",
        "owner",
        "repo",
        7,
        List.of(pendingBy(88L, "thrillhousebot[bot]"), pendingBy(89L, "thrillhousebot[bot]")));

    verify(reviewClient).deletePendingReview(any(), any(), any(), any(), eq(7), eq(89L));
  }

  @Test
  void theInlineResultCountsTheThreadedFindings() {
    var inline =
        publisher.postInlineComments(
            new InlineFindingThreads.CommentTarget(
                "Bearer tok",
                "owner",
                "repo",
                7,
                "sha",
                Optional.of(new InlineFindingThreads.PendingReview(99L, NODE_ID))),
            result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")),
            new DiffLineResolver(Map.of(FILE, PATCH)));

    assertEquals(1, inline.posted());
    assertEquals("Bug", inline.threaded().get(0).title());
    assertNull(inline.threaded().get(0).suggestionOld());
  }

  private static final List<ReviewResult.CiCheck> TEST_FAILED_LINT_PENDING =
      List.of(
          new ReviewResult.CiCheck("test", "check-run", "failing", "failure"),
          new ReviewResult.CiCheck("lint", "check-run", "pending", null));

  /** A round with findings, held or not, read while {@code checks} had not passed. */
  private static ReviewResult resultWithCi(
      ReviewState state,
      List<ReviewResult.CiCheck> checks,
      boolean ciUnreadable,
      Finding... findings) {
    return ReviewResult.builder(List.of(findings), ReviewResult.Verdict.of(state))
        .highCount(findings.length)
        .highestRisk(RiskLevel.HIGH)
        .firstReview(true)
        .offendingCiChecks(checks)
        .ciUnreadable(ciUnreadable)
        .build();
  }

  private String submittedBody() {
    var submit = ArgumentCaptor.forClass(GitHubReviewClient.SubmitReviewRequest.class);
    verify(reviewClient).submitReview(any(), any(), any(), any(), eq(7), eq(99L), submit.capture());
    return submit.getValue().body();
  }

  /**
   * What every review body of a round with findings must hold while a check has not passed: each
   * check and what it did, inside the verdict block, never under a lead-in that calls the pull
   * request clean (#933), and out of what the next round reads back as earlier findings (#455). A
   * check's bullet is looked for outside the block by its opening words, so one is caught whether
   * its name is a code span or the code element a name holding a pipe is posted as.
   */
  private static void assertNamesTheChecks(String body) {
    assertTrue(body.startsWith(VerdictDigest.START), body);
    int end = body.indexOf(VerdictDigest.END);
    int failed = body.indexOf("- Check `test` failed\n");
    int pending = body.indexOf("- Check `lint` is pending\n");
    assertTrue(failed > 0 && failed < pending && pending < end, body);
    assertTrue(body.contains("\n\n" + ReviewResult.CI_PENDING_ALSO_LEAD_IN + "\n- Check"), body);
    assertFalse(body.contains("found no issues"), body);
    assertFalse(VerdictDigest.without(body).contains("- Check "), body);
    var readBack =
        new FollowUpAnalyzer(TestMappers.strict())
            .buildPreviousFindingsContext(
                List.of(
                    GitHubReviewClient.ReviewResponse.builder(1L)
                        .body(body)
                        .state("COMMENTED")
                        .commitId("sha")
                        .user(new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]"))
                        .build()),
                BotIdentity.of("thrillhousebot[bot]"));
    assertFalse(readBack.contains("- Check "), readBack);
    assertFalse(readBack.contains(ReviewResult.CI_PENDING_ALSO_LEAD_IN), readBack);
  }

  /** The check above fails on a check's bullet left outside the verdict block, in either form. */
  @Test
  void aCheckBulletOutsideTheVerdictBlockIsCaughtInEitherForm() {
    post(
        resultWithCi(
            ReviewState.REQUEST_CHANGES, TEST_FAILED_LINT_PENDING, false, finding(1, "Bug")));
    var body = submittedBody();
    assertNamesTheChecks(body);

    for (var name : List.of("build", "a|b")) {
      var posted = new ReviewResult.CiCheck(name, "check-run", "failing", "failure").postedName();
      var stray = body + "\n\n- Check " + posted + " failed\n";

      assertThrows(AssertionFailedError.class, () -> assertNamesTheChecks(stray), stray);
    }
  }

  /** c ThrillhouseBot-test#302: a change request with a new thread, while `test` had failed. */
  @Test
  void aChangeRequestWithThreadsNamesTheChecksThatHaveNotPassed() {
    post(
        resultWithCi(
            ReviewState.REQUEST_CHANGES, TEST_FAILED_LINT_PENDING, false, finding(1, "Bug")));

    var body = submittedBody();
    assertNamesTheChecks(body);
    assertTrue(body.contains("**Changes requested: 1 finding blocks this merge.**"), body);
  }

  @Test
  void aCommentRoundWithThreadsNamesTheChecksThatHaveNotPassed() {
    post(resultWithCi(ReviewState.COMMENT, TEST_FAILED_LINT_PENDING, false, finding(1, "Bug")));

    var body = submittedBody();
    assertNamesTheChecks(body);
    assertTrue(body.contains("**Nothing in this review blocks the merge.**"), body);
  }

  /** go ThrillhouseBot-test#304: nothing new inline, the round's finding is listed in the body. */
  @Test
  void aRoundWhoseFindingsAreOnlyListedNamesTheChecksThatHaveNotPassed() {
    var elsewhere = new Finding(RiskLevel.HIGH, "src/Other.java", 1, "Bug", "desc", null, null);

    post(resultWithCi(ReviewState.REQUEST_CHANGES, TEST_FAILED_LINT_PENDING, false, elsewhere));

    verify(reviewClient, never()).createPendingReview(any(), any(), any(), any(), anyInt(), any());
    assertNamesTheChecks(fallbackReviewBody());
  }

  @Test
  void theListingPostedAfterARefusedSubmitNamesTheChecksThatHaveNotPassed() {
    when(reviewClient.submitReview(any(), any(), any(), any(), anyInt(), anyLong(), any()))
        .thenThrow(new WebApplicationException(Response.status(422).build()));

    post(
        resultWithCi(
            ReviewState.REQUEST_CHANGES, TEST_FAILED_LINT_PENDING, false, finding(1, "Bug")));

    var body = fallbackReviewBody();
    assertNamesTheChecks(body);
    assertTrue(body.contains("1 issue(s) whose inline threads were not published"), body);
  }

  @Test
  void aChangeRequestPostedWithoutAPendingReviewNamesTheChecksThatHaveNotPassed() {
    when(reviewConfig.batchedInlineReviewEnabled()).thenReturn(false);

    post(
        resultWithCi(
            ReviewState.REQUEST_CHANGES, TEST_FAILED_LINT_PENDING, false, finding(1, "Bug")));

    assertNamesTheChecks(fallbackReviewBody());
  }

  /** CI that could not be read is said too, without claiming it is what holds the verdict. */
  @Test
  void aRoundWithFindingsSaysWhenCiCouldNotBeRead() {
    post(resultWithCi(ReviewState.REQUEST_CHANGES, List.of(), true, finding(1, "Bug")));

    var body = submittedBody();
    int at = body.indexOf("\nThe CI status could not be read.\n");
    assertTrue(at > 0 && at < body.indexOf(VerdictDigest.END), body);
    assertFalse(body.contains("approval is held"), body);
    assertFalse(VerdictDigest.without(body).contains("CI status"), body);
  }

  /** Both: the checks that reported, then that the rest could not be read. */
  @Test
  void aRoundWithFindingsNamesTheChecksAndSaysTheRestCouldNotBeRead() {
    post(
        resultWithCi(
            ReviewState.REQUEST_CHANGES, TEST_FAILED_LINT_PENDING, true, finding(1, "Bug")));

    var body = submittedBody();
    assertNamesTheChecks(body);
    int at = body.indexOf("\n\nThe CI status of the other checks could not be read.\n");
    assertTrue(at > body.indexOf("- Check `lint`") && at < body.indexOf(VerdictDigest.END), body);
  }

  /**
   * A check's name is the workflow's own text, and a commit can carry any number of checks: the
   * names are clipped and counted past a limit, so the block always closes inside the body.
   */
  @Test
  void theChecksNamedInAReviewBodyAreBounded() {
    var checks = new ArrayList<ReviewResult.CiCheck>();
    for (int i = 0; i < 25; i++) {
      checks.add(
          new ReviewResult.CiCheck(
              "job-" + i + "-" + "x".repeat(500), "check-run", "failing", "f"));
    }

    post(resultWithCi(ReviewState.REQUEST_CHANGES, checks, false, finding(1, "Bug")));

    var body = submittedBody();
    assertEquals(20, body.lines().filter(line -> line.startsWith("- Check `")).count(), body);
    assertTrue(body.contains("\n- …and 5 more\n"), body);
    assertTrue(body.lines().allMatch(line -> line.length() < 400), body);
    assertTrue(body.strip().endsWith(VerdictDigest.END), body);
  }

  /**
   * A check's name is text the pull request chooses, and in the verdict block of a round with
   * findings it is posted as a name too: no link, image, mention, tag or reference in any bullet.
   */
  @Test
  void theChecksNamedBesideFindingsLinkAndReferenceNothing() {
    var checks =
        PostedNames.HOSTILE.stream()
            .map(name -> new ReviewResult.CiCheck(name, "check-run", "failing", "failure"))
            .toList();

    post(resultWithCi(ReviewState.REQUEST_CHANGES, checks, false, finding(1, "Bug")));

    var body = submittedBody();
    var bullets = body.lines().filter(line -> line.startsWith("- Check ")).toList();
    assertEquals(PostedNames.HOSTILE.size(), bullets.size(), body);
    bullets.forEach(PostedNames::assertInert);
    bullets.forEach(bullet -> assertTrue(bullet.endsWith(" failed"), bullet));
    assertTrue(body.strip().endsWith(VerdictDigest.END), body);
  }

  /**
   * The longest a named check can be posted: a name of the clipped length in which every character
   * is written as a reference (a pipe makes the name a code element, and an at sign is the longest
   * of them). Twenty such bullets still leave the block closed inside GitHub's comment limit.
   */
  @Test
  void theLongestPostedCheckNamesStillLeaveTheBlockClosed() {
    var checks = new ArrayList<ReviewResult.CiCheck>();
    for (int i = 0; i < 25; i++) {
      checks.add(new ReviewResult.CiCheck("|" + "@".repeat(500), "check-run", "failing", "f"));
    }

    post(resultWithCi(ReviewState.REQUEST_CHANGES, checks, false, finding(1, "Bug")));

    var body = submittedBody();
    var bullets = body.lines().filter(line -> line.startsWith("- Check <code>")).toList();
    assertEquals(20, bullets.size(), body);
    bullets.forEach(PostedNames::assertInert);
    assertTrue(bullets.stream().allMatch(bullet -> bullet.length() < 2400), bullets.get(0));
    assertTrue(body.contains("\n- …and 5 more\n"), body);
    assertTrue(body.strip().endsWith(VerdictDigest.END), body);
    assertTrue(body.length() < CommentBodyLimit.MAX_LENGTH, "length " + body.length());
  }

  /** At the limit every check is named and nothing is counted as left out. */
  @Test
  void exactlyAsManyChecksAsTheLimitAreAllNamed() {
    var checks = new ArrayList<ReviewResult.CiCheck>();
    for (int i = 0; i < 20; i++) {
      checks.add(new ReviewResult.CiCheck("job-" + i, "check-run", "failing", "failure"));
    }

    post(resultWithCi(ReviewState.REQUEST_CHANGES, checks, false, finding(1, "Bug")));

    var body = submittedBody();
    assertEquals(20, body.lines().filter(line -> line.startsWith("- Check `")).count(), body);
    assertTrue(body.contains("- Check `job-19` failed\n"), body);
    assertFalse(body.contains("more"), body);
  }

  /**
   * The opposite direction: a comment round whose threads post one by one has no body to carry a
   * verdict, and a failed check does not make it post one.
   */
  @Test
  void aCommentRoundWithNoBodyStillPostsNoneWhenACheckFailed() {
    when(reviewConfig.batchedInlineReviewEnabled()).thenReturn(false);

    post(resultWithCi(ReviewState.COMMENT, TEST_FAILED_LINT_PENDING, false, finding(1, "Bug")));

    verify(reviewClient).createPullRequestComment(any(), any(), any(), any(), eq(7), any());
    verify(reviewClient, never()).createReview(any(), any(), any(), any(), anyInt(), any());
  }

  /** And a round whose checks all passed says nothing about CI. */
  @Test
  void aRoundWithFindingsAndGreenChecksSaysNothingAboutCi() {
    post(resultWithCi(ReviewState.REQUEST_CHANGES, List.of(), false, finding(1, "Bug")));

    var body = submittedBody();
    assertFalse(body.contains("- Check `"), body);
    assertFalse(body.contains("CI status"), body);
    assertFalse(body.contains(ReviewResult.CI_PENDING_ALSO_LEAD_IN), body);
  }

  private static final GitHubReviewClient.ReviewResponse.User BOT =
      new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]");

  /** #1767: the pending review would not open, so the inline comment posted on its own. */
  private void separateCommentThenReviewPostFails(int status) {
    when(reviewClient.createPendingReview(any(), any(), any(), any(), anyInt(), any()))
        .thenThrow(new WebApplicationException(Response.status(500).build()));
    when(reviewClient.createPullRequestComment(any(), any(), any(), any(), anyInt(), any()))
        .thenReturn(new GitHubReviewClient.PullRequestCommentResponse(41L, "c", FILE, 1));
    when(reviewClient.createReview(any(), any(), any(), any(), anyInt(), any()))
        .thenThrow(new WebApplicationException(Response.status(status).build()));
  }

  @Test
  void aLostReviewPostDeletesTheCommentsPostedOnTheirOwnWhenNoReviewLanded() {
    separateCommentThenReviewPostFails(500);
    // GitHub wraps the lone comment in a review of its own, with no body.
    when(reviewClient.listReviews(any(), any(), any(), any(), eq(7)))
        .thenReturn(
            List.of(
                GitHubReviewClient.ReviewResponse.builder(50L)
                    .body("")
                    .state("COMMENTED")
                    .commitId("sha")
                    .user(BOT)
                    .build()));

    var round = result(ReviewState.REQUEST_CHANGES, finding(1, "Bug"));
    var failure = assertThrows(ReviewPostException.class, () -> post(round));

    verify(reviewClient)
        .deletePullRequestComment(any(), any(), eq("owner"), eq("repo"), eq(7), eq(41L));
    assertTrue(failure.mayHaveLanded());
    assertEquals(0, failure.threadsLeft());
    // A lost write can show up late, so the comments go only after a second read misses it too.
    verify(reviewClient, times(2)).listReviews(any(), any(), any(), any(), eq(7));
  }

  @Test
  void aReviewThatShowsUpOnTheSecondReadCountsTheRoundAsPosted() {
    separateCommentThenReviewPostFails(502);
    var wrapper =
        GitHubReviewClient.ReviewResponse.builder(50L)
            .body("")
            .state("COMMENTED")
            .commitId("sha")
            .user(BOT)
            .build();
    when(reviewClient.listReviews(any(), any(), any(), any(), eq(7)))
        .thenReturn(List.of(wrapper))
        .thenReturn(
            List.of(
                wrapper,
                GitHubReviewClient.ReviewResponse.builder(51L)
                    .body("Changes requested")
                    .state("CHANGES_REQUESTED")
                    .commitId("sha")
                    .user(BOT)
                    .build()));
    var bug = finding(1, "Bug");

    var posted =
        publisher.postReview(
            "Bearer tok",
            "owner",
            "repo",
            7,
            "sha",
            result(ReviewState.REQUEST_CHANGES, bug),
            new DiffLineResolver(Map.of(FILE, PATCH)));

    assertEquals(ManifestThreads.PostedThreads.of(List.of(bug)), posted);
    verify(reviewClient, never())
        .deletePullRequestComment(any(), any(), any(), any(), anyInt(), anyLong());
  }

  @Test
  void aSecondReadThatFailsDeletesNothing() {
    separateCommentThenReviewPostFails(500);
    when(reviewClient.listReviews(any(), any(), any(), any(), eq(7)))
        .thenReturn(List.of())
        .thenThrow(new RuntimeException("read timeout"));

    var round = result(ReviewState.REQUEST_CHANGES, finding(1, "Bug"));
    var failure = assertThrows(ReviewPostException.class, () -> post(round));

    assertEquals(1, failure.threadsLeft());
    assertEquals("read timeout", failure.getSuppressed()[0].getMessage());
    verify(reviewClient, never())
        .deletePullRequestComment(any(), any(), any(), any(), anyInt(), anyLong());
  }

  /**
   * A listing cut at its size limit may have left this round's review out: past 6,000 reviews with
   * no {@code Link} header, the forward walk stops at page 60, and the review is on page 61.
   */
  @Test
  void aListingCutAtItsLimitThatMissesTheReviewDeletesNothing() {
    separateCommentThenReviewPostFails(500);
    var someone = new GitHubReviewClient.ReviewResponse.User("someone");
    var perPage = GitHubReviewClient.REVIEWS_PER_PAGE;
    when(reviewClient.listReviews(any(), any(), any(), any(), anyInt())).thenCallRealMethod();
    when(reviewClient.lastReviewPage(any(), any(), any(), any(), anyInt()))
        .thenThrow(new ProcessingException("no Link header"));
    when(reviewClient.listReviewsPage(any(), any(), any(), any(), eq(7), eq(perPage), anyInt()))
        .thenAnswer(
            call -> {
              int page = call.getArgument(6);
              if (page > 60) {
                return List.of(
                    GitHubReviewClient.ReviewResponse.builder(900_000L)
                        .body("Changes requested")
                        .state("CHANGES_REQUESTED")
                        .commitId("sha")
                        .user(BOT)
                        .build());
              }
              return LongStream.range(0, perPage)
                  .mapToObj(
                      i ->
                          GitHubReviewClient.ReviewResponse.builder(page * 1_000L + i)
                              .body("looks fine")
                              .state("COMMENTED")
                              .commitId("sha")
                              .user(someone)
                              .build())
                  .toList();
            });

    var round = result(ReviewState.REQUEST_CHANGES, finding(1, "Bug"));
    var failure = assertThrows(ReviewPostException.class, () -> post(round));

    assertEquals(1, failure.threadsLeft());
    assertEquals(0, failure.getSuppressed().length, "the listings were read, not lost");
    verify(reviewClient, never())
        .deletePullRequestComment(any(), any(), any(), any(), anyInt(), anyLong());
  }

  @Test
  void aCommentAlreadyGoneCountsAsDeleted() {
    separateCommentThenReviewPostFails(500);
    doThrow(new WebApplicationException(Response.status(404).build()))
        .when(reviewClient)
        .deletePullRequestComment(any(), any(), any(), any(), anyInt(), anyLong());

    var round = result(ReviewState.REQUEST_CHANGES, finding(1, "Bug"));
    var failure = assertThrows(ReviewPostException.class, () -> post(round));

    assertEquals(0, failure.threadsLeft());
  }

  @Test
  void aWaitCutShortBeforeTheSecondReadDeletesNothing() {
    separateCommentThenReviewPostFails(500);
    var interrupted =
        new WithdrawalTiming() {
          @Override
          public boolean pause(Duration delay) {
            return false;
          }
        };
    var stranded =
        new StrandedThreads(reviewClient, BotIdentity.of("thrillhousebot[bot]"), interrupted);
    var request =
        ReviewPublisher.PostReviewRequest.builder("owner", "repo", 7)
            .auth("Bearer tok")
            .commitSha("sha")
            .result(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")))
            .lineResolver(new DiffLineResolver(Map.of(FILE, PATCH)))
            .build();
    var lost = ReviewPostException.ambiguous("review lost", null);
    var comments = List.of(41L);

    var failure =
        assertThrows(ReviewPostException.class, () -> stranded.settle(request, comments, lost));

    assertEquals(1, failure.threadsLeft());
    verify(reviewClient).listReviews(any(), any(), any(), any(), eq(7));
    verify(reviewClient, never())
        .deletePullRequestComment(any(), any(), any(), any(), anyInt(), anyLong());
  }

  /** The case on installs that do not batch: every comment is posted on its own (#1767). */
  @Test
  void withBatchingOffALostReviewPostDeletesTheLoneCommentsWhenBothReadsMissIt() {
    when(reviewConfig.batchedInlineReviewEnabled()).thenReturn(false);
    when(reviewClient.createPullRequestComment(any(), any(), any(), any(), anyInt(), any()))
        .thenReturn(new GitHubReviewClient.PullRequestCommentResponse(41L, "c", FILE, 1))
        .thenReturn(new GitHubReviewClient.PullRequestCommentResponse(42L, "c", FILE, 2));
    when(reviewClient.createReview(any(), any(), any(), any(), anyInt(), any()))
        .thenThrow(new WebApplicationException(Response.status(504).build()));
    when(reviewClient.listReviews(any(), any(), any(), any(), eq(7)))
        .thenReturn(
            List.of(
                GitHubReviewClient.ReviewResponse.builder(50L)
                    .body("")
                    .state("COMMENTED")
                    .commitId("sha")
                    .user(BOT)
                    .build()));

    var round = result(ReviewState.REQUEST_CHANGES, finding(1, "Bug"), finding(2, "Other"));
    var failure = assertThrows(ReviewPostException.class, () -> post(round));

    verify(reviewClient, never()).createPendingReview(any(), any(), any(), any(), anyInt(), any());
    verify(reviewClient, times(2)).listReviews(any(), any(), any(), any(), eq(7));
    verify(reviewClient).deletePullRequestComment(any(), any(), any(), any(), eq(7), eq(41L));
    verify(reviewClient).deletePullRequestComment(any(), any(), any(), any(), eq(7), eq(42L));
    assertEquals(0, failure.threadsLeft());
    assertEquals(List.of(StrandedThreads.RECHECK_DELAY), waits);
  }

  @Test
  void aLostReviewPostThatReadsAsPostedCountsTheRoundAsPosted() {
    separateCommentThenReviewPostFails(502);
    when(reviewClient.listReviews(any(), any(), any(), any(), eq(7)))
        .thenReturn(
            List.of(
                GitHubReviewClient.ReviewResponse.builder(50L)
                    .body("")
                    .state("COMMENTED")
                    .commitId("sha")
                    .user(BOT)
                    .build(),
                GitHubReviewClient.ReviewResponse.builder(51L)
                    .body("Changes requested")
                    .state("CHANGES_REQUESTED")
                    .commitId("sha")
                    .user(BOT)
                    .build()));
    var bug = finding(1, "Bug");

    var posted =
        publisher.postReview(
            "Bearer tok",
            "owner",
            "repo",
            7,
            "sha",
            result(ReviewState.REQUEST_CHANGES, bug),
            new DiffLineResolver(Map.of(FILE, PATCH)));

    assertEquals(ManifestThreads.PostedThreads.of(List.of(bug)), posted);
    verify(reviewClient, never())
        .deletePullRequestComment(any(), any(), any(), any(), anyInt(), anyLong());
  }

  @Test
  void aLostReviewPostWhoseReviewsCannotBeReadDeletesNothing() {
    separateCommentThenReviewPostFails(500);
    when(reviewClient.listReviews(any(), any(), any(), any(), eq(7)))
        .thenThrow(new RuntimeException("read timeout"));

    var round = result(ReviewState.REQUEST_CHANGES, finding(1, "Bug"));
    var failure = assertThrows(ReviewPostException.class, () -> post(round));

    verify(reviewClient, never())
        .deletePullRequestComment(any(), any(), any(), any(), anyInt(), anyLong());
    assertEquals(1, failure.threadsLeft());
    assertEquals(500, ((WebApplicationException) failure.getCause()).getResponse().getStatus());
    assertEquals("read timeout", failure.getSuppressed()[0].getMessage());
  }

  @Test
  void aCommentThatCannotBeDeletedIsCountedAndTheRoundStillFails() {
    separateCommentThenReviewPostFails(500);
    doThrow(new WebApplicationException(Response.status(500).build()))
        .when(reviewClient)
        .deletePullRequestComment(any(), any(), any(), any(), anyInt(), anyLong());

    try (var log = CapturedLog.of(StrandedThreads.class)) {
      var round = result(ReviewState.REQUEST_CHANGES, finding(1, "Bug"));
      var failure = assertThrows(ReviewPostException.class, () -> post(round));

      assertEquals(1, failure.threadsLeft());
      var warnings = log.at(Level.WARNING);
      assertTrue(
          warnings.stream().anyMatch(line -> line.contains("Could not delete inline comment 41")),
          warnings.toString());
    }
  }

  @Test
  void onlyTheBotsSubmittedReviewOnThisHeadWithABodyReadsAsThisRoundsReview() {
    separateCommentThenReviewPostFails(500);
    var earlier =
        GitHubReviewClient.ReviewResponse.builder(10L)
            .body("earlier")
            .state("COMMENTED")
            .commitId("sha")
            .user(BOT)
            .build();
    when(reviewClient.listReviews(any(), any(), any(), any(), eq(7)))
        .thenReturn(
            List.of(
                earlier,
                GitHubReviewClient.ReviewResponse.builder(11L)
                    .body("body")
                    .state("COMMENTED")
                    .commitId("sha")
                    .user(null)
                    .build(),
                GitHubReviewClient.ReviewResponse.builder(12L)
                    .body("body")
                    .state("COMMENTED")
                    .commitId("sha")
                    .user(new GitHubReviewClient.ReviewResponse.User("someone"))
                    .build(),
                GitHubReviewClient.ReviewResponse.builder(13L)
                    .body("body")
                    .state("PENDING")
                    .commitId("sha")
                    .user(BOT)
                    .build(),
                GitHubReviewClient.ReviewResponse.builder(14L)
                    .body("body")
                    .state("COMMENTED")
                    .commitId("old")
                    .user(BOT)
                    .build(),
                GitHubReviewClient.ReviewResponse.builder(15L)
                    .body(null)
                    .state("COMMENTED")
                    .commitId("sha")
                    .user(BOT)
                    .build(),
                GitHubReviewClient.ReviewResponse.builder(16L)
                    .body(" ")
                    .state("COMMENTED")
                    .commitId("sha")
                    .user(BOT)
                    .build()));
    var request =
        ReviewPublisher.PostReviewRequest.builder("owner", "repo", 7)
            .auth("Bearer tok")
            .commitSha("sha")
            .result(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")))
            .lineResolver(new DiffLineResolver(Map.of(FILE, PATCH)))
            .priorReviews(List.of(earlier))
            .build();

    assertThrows(ReviewPostException.class, () -> publisher.postReview(request));

    verify(reviewClient).deletePullRequestComment(any(), any(), any(), any(), eq(7), eq(41L));
  }

  /** A post request for the round of {@link #post} whose earlier listing of reviews failed. */
  private static ReviewPublisher.PostReviewRequest withoutEarlierListing(ReviewResult result) {
    return new ReviewPublisher.PostReviewRequest(
        "Bearer tok",
        "owner",
        "repo",
        7,
        "sha",
        result,
        new DiffLineResolver(Map.of(FILE, PATCH)),
        false,
        List.of(),
        "",
        List.of(),
        InlineFindingThreads.NO_BASIS,
        false,
        InlineComments.NONE,
        InlineFindingThreads.NO_PROVENANCE,
        false,
        false);
  }

  /**
   * With no earlier listing, a bot review on this head may be an earlier round's, so whether this
   * round's landed cannot be told: nothing is deleted, the round fails and says what remains.
   */
  @Test
  void withNoEarlierListingABotReviewOnThisHeadLeavesTheCommentsAndFails() {
    separateCommentThenReviewPostFails(500);
    when(reviewClient.listReviews(any(), any(), any(), any(), eq(7)))
        .thenReturn(
            List.of(
                GitHubReviewClient.ReviewResponse.builder(10L)
                    .body("earlier")
                    .state("COMMENTED")
                    .commitId("sha")
                    .user(BOT)
                    .build()));
    var request = withoutEarlierListing(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")));

    var failure = assertThrows(ReviewPostException.class, () -> publisher.postReview(request));

    assertEquals(1, failure.threadsLeft());
    verify(reviewClient, never())
        .deletePullRequestComment(any(), any(), any(), any(), anyInt(), anyLong());
  }

  /**
   * With nothing on the head that could be the review, an unread earlier listing changes nothing.
   */
  @Test
  void withNoEarlierListingAndNoBotReviewOnThisHeadTheCommentsAreDeleted() {
    separateCommentThenReviewPostFails(500);
    when(reviewClient.listReviews(any(), any(), any(), any(), eq(7)))
        .thenReturn(
            List.of(
                GitHubReviewClient.ReviewResponse.builder(50L)
                    .body("")
                    .state("COMMENTED")
                    .commitId("sha")
                    .user(BOT)
                    .build()));
    var request = withoutEarlierListing(result(ReviewState.REQUEST_CHANGES, finding(1, "Bug")));

    var failure = assertThrows(ReviewPostException.class, () -> publisher.postReview(request));

    assertEquals(0, failure.threadsLeft());
    verify(reviewClient).deletePullRequestComment(any(), any(), any(), any(), eq(7), eq(41L));
  }

  @Test
  void aRefusedReviewWhoseCommentFallbackFailedLeavesTheCommentsAndSaysSo() {
    separateCommentThenReviewPostFails(422);
    when(commentClient.createComment(any(), any(), any(), any(), anyInt(), any()))
        .thenThrow(new RuntimeException("comment failed"));

    var round = result(ReviewState.REQUEST_CHANGES, finding(1, "Bug"));
    var failure = assertThrows(ReviewPostException.class, () -> post(round));

    assertFalse(failure.mayHaveLanded());
    assertEquals(1, failure.threadsLeft());
    assertEquals("comment failed", failure.getSuppressed()[0].getMessage());
    verify(reviewClient, never()).listReviews(any(), any(), any(), any(), anyInt());
    verify(reviewClient, never())
        .deletePullRequestComment(any(), any(), any(), any(), anyInt(), anyLong());
  }

  /**
   * A refused review whose body the comment fallback posts is a posted round: nothing fails, so the
   * comments posted on their own are threads of that round and stay, tracked like any other.
   */
  @Test
  void aRefusedReviewWhoseCommentFallbackPostedKeepsTheCommentsAsThatRoundsThreads() {
    separateCommentThenReviewPostFails(422);

    var round = result(ReviewState.REQUEST_CHANGES, finding(1, "Bug"));
    assertDoesNotThrow(() -> post(round));

    verify(commentClient).createComment(any(), any(), any(), any(), eq(7), any());
    verify(reviewClient, never()).listReviews(any(), any(), any(), any(), anyInt());
    verify(reviewClient, never())
        .deletePullRequestComment(any(), any(), any(), any(), anyInt(), anyLong());
  }

  /**
   * A round with no inline comment posts its findings in the review body alone, so a lost post of
   * it has no comment to settle and reads nothing.
   */
  @Test
  void aLostReviewPostWithNoInlineCommentReadsNothing() {
    separateCommentThenReviewPostFails(500);

    // A file the pull request does not change: the finding goes into the review body.
    var round =
        result(
            ReviewState.REQUEST_CHANGES,
            new Finding(RiskLevel.HIGH, "Other.java", 1, "Bug", "desc", null, null));
    var failure = assertThrows(ReviewPostException.class, () -> post(round));

    assertTrue(failure.mayHaveLanded());
    assertEquals(0, failure.threadsLeft());
    verify(reviewClient, never())
        .createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
    verify(reviewClient, never()).listReviews(any(), any(), any(), any(), anyInt());
  }

  @Test
  void aCommentPostedWithNoIdIsCountedAsLeftWhenTheReviewDidNotLand() {
    separateCommentThenReviewPostFails(500);
    when(reviewClient.createPullRequestComment(any(), any(), any(), any(), anyInt(), any()))
        .thenReturn(null);
    when(reviewClient.listReviews(any(), any(), any(), any(), eq(7))).thenReturn(List.of());

    var round = result(ReviewState.REQUEST_CHANGES, finding(1, "Bug"));
    var failure = assertThrows(ReviewPostException.class, () -> post(round));

    // GitHub accepted the comment, so it is on the pull request; with no id, no delete can name it.
    assertEquals(1, failure.threadsLeft());
    verify(reviewClient, never())
        .deletePullRequestComment(any(), any(), any(), any(), anyInt(), anyLong());
  }

  @Test
  void aLostListingAfterABatchedSubmitWasRefusedTakesNoCommentBack() {
    when(reviewClient.submitReview(any(), any(), any(), any(), anyInt(), anyLong(), any()))
        .thenThrow(new WebApplicationException(Response.status(422).build()));
    when(reviewClient.createReview(any(), any(), any(), any(), anyInt(), any()))
        .thenThrow(new WebApplicationException(Response.status(500).build()));

    var round = result(ReviewState.REQUEST_CHANGES, finding(1, "Bug"));
    var failure = assertThrows(ReviewPostException.class, () -> post(round));

    assertEquals(0, failure.threadsLeft());
    verify(reviewClient).deletePendingReview(any(), any(), any(), any(), eq(7), eq(99L));
    verify(reviewClient, never()).listReviews(any(), any(), any(), any(), anyInt());
    verify(reviewClient, never())
        .deletePullRequestComment(any(), any(), any(), any(), anyInt(), anyLong());
  }
}
