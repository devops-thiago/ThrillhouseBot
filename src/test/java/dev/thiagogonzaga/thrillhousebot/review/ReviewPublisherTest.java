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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.CommentBodyLimit;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.webhook.TriggerDetector;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/**
 * Unit tests for {@link ReviewPublisher#publishSummary}'s and {@link
 * ReviewPublisher#followUpDeltaSection}'s posting conditions.
 */
class ReviewPublisherTest {

  private final GitHubCommentClient commentClient = mock(GitHubCommentClient.class);

  private final GitHubReviewClient reviewClient = mock(GitHubReviewClient.class);

  private final ReviewThreadService reviewThreadService = mock(ReviewThreadService.class);

  private final ThrillhouseConfig config = mock(ThrillhouseConfig.class);

  private final ThrillhouseConfig.ReviewConfig reviewConfig =
      mock(ThrillhouseConfig.ReviewConfig.class);
  private final ThrillhouseConfig.GitHubConfig githubConfig =
      mock(ThrillhouseConfig.GitHubConfig.class);

  private final ThrillhouseConfig.FollowUpSummaryConfig followUpSummaryConfig =
      mock(ThrillhouseConfig.FollowUpSummaryConfig.class);

  private final ThrillhouseConfig.AgentNextStepsConfig agentNextStepsConfig =
      mock(ThrillhouseConfig.AgentNextStepsConfig.class);

  private final ReviewPublisher publisher =
      new ReviewPublisher(
          reviewClient,
          commentClient,
          reviewThreadService,
          mock(SuggestionFormatter.class),
          mock(FollowUpAnalyzer.class),
          mock(PrLabeler.class),
          config,
          BotIdentity.of("thrillhousebot"),
          new PendingReviewGuard(),
          new StrandedThreads(
              reviewClient, BotIdentity.of("thrillhousebot"), new WithdrawalTiming()));

  @BeforeEach
  void stubReviewConfig() {
    reviewStubs();
    when(followUpSummaryConfig.enabled()).thenReturn(false);
  }

  private void followUpSummaryEnabled(boolean enabled) {
    when(followUpSummaryConfig.enabled()).thenReturn(enabled);
  }

  private void reviewStubs() {
    when(config.review()).thenReturn(reviewConfig);
    when(config.github()).thenReturn(githubConfig);
    when(githubConfig.writeRetryBudget()).thenReturn(Duration.ofMinutes(5));
    when(reviewConfig.followUpSummary()).thenReturn(followUpSummaryConfig);
    when(reviewConfig.agentNextSteps()).thenReturn(agentNextStepsConfig);
    when(agentNextStepsConfig.enabled()).thenReturn(false);
  }

  private static ReviewResult followUpResult(List<ReviewResult.PreviousFindingStatus> statuses) {
    return ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
        .summaryMarkdown("summary")
        .previousStatuses(statuses)
        .build();
  }

  private static final ReviewResult RESOLVED_FOLLOW_UP =
      followUpResult(List.of(new ReviewResult.PreviousFindingStatus(1, "resolved", "fixed")));

  private static final ReviewResult SUPERSEDED_RESULT =
      followUpResult(List.of(new ReviewResult.PreviousFindingStatus(1, "superseded", "code gone")));

  private static ReviewResult approvedOnCi() {
    return followUpResult(List.of());
  }

  private static final String LONG_RUN_PATH =
      "src/A" + "\u0301".repeat(CombiningMarks.MAX_RUN + 10) + ".java";

  /**
   * The summary on the pull request is edited from the text GitHub holds. A path it names can hold
   * a longer run of combining marks than a comment keeps when it is read, and written back from the
   * cut text the comment named another file.
   */
  @Test
  void refreshingTheCiStateWritesTheRestOfTheSummaryBackAsItWasPosted() {
    var bot = new GitHubReviewClient.ReviewResponse.User("thrillhousebot");
    var marked =
        PrSummaryGenerator.SUMMARY_HEADING
            + "\n\n- `"
            + LONG_RUN_PATH
            + ":3`\n\n"
            + CiSummarySections.wrap(CiSummarySections.HOLD, "cannot be approved");
    when(commentClient.listComments(anyString(), anyString(), anyString(), anyString(), anyInt()))
        .thenReturn(List.of(IssueComments.of(77L, marked, bot)));

    publisher.refreshCiState("auth", "o", "r", 1, approvedOnCi(), ReviewConfidenceTest.UNCAPPED);

    var edited = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .updateComment(
            anyString(), anyString(), anyString(), anyString(), eq(77L), edited.capture());
    assertTrue(edited.getValue().body().contains("- `" + LONG_RUN_PATH + ":3`"));
    assertFalse(edited.getValue().body().contains("cannot be approved"));
  }

  /** A round that renders the summary GitHub already holds spends no write, long run or not. */
  @Test
  void aSummaryHoldingALongRunOfMarksIsNotRewrittenWhenItIsUnchanged() {
    reviewStubs();
    var bot = new GitHubReviewClient.ReviewResponse.User("thrillhousebot");
    var summary = PrSummaryGenerator.SUMMARY_HEADING + "\n\n- `" + LONG_RUN_PATH + ":3`\n";
    var round =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .summaryMarkdown(summary)
            .build();
    publisher.publishSummary(SummaryRequests.of("auth", "o", "r", 1, round, true));
    var created = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), created.capture());
    assertTrue(created.getValue().body().contains(LONG_RUN_PATH));
    when(commentClient.listComments(anyString(), anyString(), anyString(), anyString(), anyInt()))
        .thenReturn(List.of(IssueComments.of(77L, created.getValue().body(), bot)));

    publisher.publishSummary(SummaryRequests.of("auth", "o", "r", 1, round, false));

    verify(commentClient, never())
        .updateComment(anyString(), anyString(), anyString(), anyString(), anyLong(), any());
  }

  @Test
  void refreshingTheCiStateEditsOnlyASummaryWithMarkedSections() {
    var bot = new GitHubReviewClient.ReviewResponse.User("thrillhousebot");
    var marked =
        PrSummaryGenerator.SUMMARY_HEADING
            + "\n\n"
            + CiSummarySections.wrap(CiSummarySections.HOLD, "cannot be approved");
    when(commentClient.listComments(anyString(), anyString(), anyString(), anyString(), anyInt()))
        .thenReturn(List.of(IssueComments.of(77L, marked, bot)))
        .thenReturn(
            List.of(
                IssueComments.of(78L, PrSummaryGenerator.SUMMARY_HEADING + "\n\nunmarked", bot)))
        .thenReturn(List.of());

    publisher.refreshCiState("auth", "o", "r", 1, approvedOnCi(), ReviewConfidenceTest.UNCAPPED);
    publisher.refreshCiState("auth", "o", "r", 1, approvedOnCi(), ReviewConfidenceTest.UNCAPPED);
    publisher.refreshCiState("auth", "o", "r", 1, approvedOnCi(), ReviewConfidenceTest.UNCAPPED);

    var edited = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .updateComment(
            anyString(), anyString(), anyString(), anyString(), eq(77L), edited.capture());
    assertTrue(edited.getValue().body().contains("the held approval was posted"));
    verify(commentClient, never())
        .updateComment(anyString(), anyString(), anyString(), anyString(), eq(78L), any());
  }

  @Test
  void followUpWithSupersededFindingEditsTheExistingSummaryInPlace() {
    var bot = new GitHubReviewClient.ReviewResponse.User("thrillhousebot");
    // Two summary comments (e.g. /summary re-posted one): the newest is the one edited.
    when(commentClient.listComments(anyString(), anyString(), anyString(), anyString(), anyInt()))
        .thenReturn(
            List.of(
                IssueComments.of(66L, PrSummaryGenerator.SUMMARY_HEADING + "\n\nolder", bot),
                IssueComments.of(77L, PrSummaryGenerator.SUMMARY_HEADING + "\n\nstale", bot)));

    assertTrue(
        publisher
            .publishSummary(SummaryRequests.of("auth", "o", "r", 1, SUPERSEDED_RESULT, false))
            .standsIn());

    verify(commentClient)
        .updateComment(anyString(), anyString(), anyString(), anyString(), eq(77L), any());
    verify(commentClient, never())
        .createComment(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
  }

  @Test
  void followUpWithSupersededFindingIgnoresNewerConversationalHeadingReference() {
    var bot = new GitHubReviewClient.ReviewResponse.User("thrillhousebot");
    when(commentClient.listComments(anyString(), anyString(), anyString(), anyString(), anyInt()))
        .thenReturn(
            List.of(
                IssueComments.of(
                    66L,
                    ReviewResult.truncationNotice(2)
                        + PrSummaryGenerator.SUMMARY_HEADING
                        + "\n\nstale",
                    bot),
                IssueComments.of(
                    77L,
                    "As noted in the "
                        + PrSummaryGenerator.SUMMARY_HEADING
                        + ", this was reviewed.",
                    bot)));

    assertTrue(
        publisher
            .publishSummary(SummaryRequests.of("auth", "o", "r", 1, SUPERSEDED_RESULT, false))
            .standsIn());

    verify(commentClient)
        .updateComment(anyString(), anyString(), anyString(), anyString(), eq(66L), any());
    verify(commentClient, never())
        .updateComment(anyString(), anyString(), anyString(), anyString(), eq(77L), any());
  }

  @Test
  void followUpWithSupersededFindingPostsANewSummaryWhenNoneExists() {
    // None of these is the bot's summary: no author, another author, no body, unrelated body.
    var bot = new GitHubReviewClient.ReviewResponse.User("thrillhousebot");
    when(commentClient.listComments(anyString(), anyString(), anyString(), anyString(), anyInt()))
        .thenReturn(
            List.of(
                IssueComments.of(1L, PrSummaryGenerator.SUMMARY_HEADING, null),
                IssueComments.of(
                    2L,
                    PrSummaryGenerator.SUMMARY_HEADING,
                    new GitHubReviewClient.ReviewResponse.User("someone-else")),
                IssueComments.of(3L, null, bot),
                IssueComments.of(4L, "just a reply", bot)));

    assertTrue(
        publisher
            .publishSummary(SummaryRequests.of("auth", "o", "r", 1, SUPERSEDED_RESULT, false))
            .standsIn());

    verify(commentClient)
        .createComment(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
  }

  private static final GitHubReviewClient.ReviewResponse.User BOT =
      new GitHubReviewClient.ReviewResponse.User("thrillhousebot");

  /** The body the publisher posts for {@code summary}: the marker line, then the summary. */
  private static String posted(String summary) {
    return PrSummaryGenerator.SUMMARY_MARKER + "\n" + EMPTY_MANIFEST + "\n" + summary;
  }

  private static final String EMPTY_MANIFEST = "<!-- thrillhousebot:findings v=1 [] -->";

  @Test
  void publishSummaryWithPartialConfigTreatsAgentNextStepsAsOff() {
    var partial =
        new ReviewPublisher(
            reviewClient,
            commentClient,
            reviewThreadService,
            mock(SuggestionFormatter.class),
            mock(FollowUpAnalyzer.class),
            mock(PrLabeler.class),
            configWithGithubOnly(),
            BotIdentity.of("thrillhousebot"),
            new PendingReviewGuard(),
            new StrandedThreads(
                reviewClient, BotIdentity.of("thrillhousebot"), new WithdrawalTiming()));
    var firstReview =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .summaryMarkdown(PrSummaryGenerator.SUMMARY_HEADING)
            .build();

    assertTrue(
        partial
            .publishSummary(SummaryRequests.of("auth", "o", "r", 1, firstReview, false))
            .standsIn());

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    assertFalse(body.getValue().body().contains(AgentNextSteps.SECTION_HEADING));
  }

  private static ThrillhouseConfig configWithGithubOnly() {
    var config = mock(ThrillhouseConfig.class);
    var github = mock(ThrillhouseConfig.GitHubConfig.class);
    when(config.github()).thenReturn(github);
    when(github.writeRetryBudget()).thenReturn(Duration.ofMinutes(5));
    return config;
  }

  /** The failure notice the publisher posts on pull request {@code o/r#1}, as GitHub gets it. */
  private String postedFailureNotice(ReviewPublisher failing) {
    return postedFailureNotice(failing, 0);
  }

  private String postedFailureNotice(ReviewPublisher failing, int threadsLeft) {
    failing.postFailureNotice("auth", "o", "r", 1, threadsLeft);
    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    return body.getValue().body();
  }

  private ReviewPublisher publisherFor(BotIdentity identity) {
    return new ReviewPublisher(
        reviewClient,
        commentClient,
        reviewThreadService,
        mock(SuggestionFormatter.class),
        mock(FollowUpAnalyzer.class),
        mock(PrLabeler.class),
        config,
        identity,
        new PendingReviewGuard(),
        new StrandedThreads(reviewClient, identity, new WithdrawalTiming()));
  }

  @Test
  void theFailureNoticeAsksForTheReviewWithTheDefaultMention() {
    assertEquals(
        OutdatedOutputHider.reviewFailedOpening(BrandChrome.proseName(BotIdentity.from(null)))
            + "\n\nThe review service encountered an error. Please reply with `/review` or"
            + " `@thrillhousebot review` to retry.",
        postedFailureNotice(publisherFor(BotIdentity.from(null))));
  }

  /** #1767: a failed round's lone inline comments are named, since no later round tracks them. */
  @Test
  void theFailureNoticeSaysAnInlineCommentTheRoundPostedMayRemain() {
    var body = postedFailureNotice(publisherFor(BotIdentity.from(null)), 1);

    assertTrue(
        body.endsWith(
            """


            An inline comment this attempt posted may still be on the pull request. Later \
            reviews do not track it, so resolve it by hand once it is dealt with."""),
        body);
  }

  @Test
  void theFailureNoticeCountsTheInlineCommentsTheRoundPostedThatMayRemain() {
    var body = postedFailureNotice(publisherFor(BotIdentity.from(null)), 3);

    assertTrue(
        body.endsWith(
            """


            3 inline comments this attempt posted may still be on the pull request. Later \
            reviews do not track them, so resolve them by hand once they are dealt with."""),
        body);
  }

  /**
   * The notice spelt the mention out as {@code @Thrillhousebot}, which only the default logins
   * answer: on an App with its own slug the retry it advised did nothing.
   */
  @Test
  void theFailureNoticeAsksForTheReviewWithTheMentionTheBotAnswersTo() {
    when(githubConfig.botLogins()).thenReturn(List.of("acme-reviewer[bot]"));
    var body = postedFailureNotice(publisherFor(BotIdentity.from(githubConfig.botLogins())));

    var advised = Pattern.compile("`(@[^`]+)`").matcher(body);
    assertTrue(advised.find(), body);
    assertEquals("@acme-reviewer review", advised.group(1));
    assertTrue(new TriggerDetector(config).isReviewTrigger(advised.group(1)));
    assertFalse(body.toLowerCase(Locale.ROOT).contains("@thrillhouse"), body);
  }

  /**
   * The operator sets the logins and nothing checks them for a backtick, which would close the
   * notice's code span early. The mention is written as /help writes it, its backticks taken out.
   */
  @Test
  void theFailureNoticeKeepsTheMentionInOneCodeSpan() {
    var body = postedFailureNotice(publisherFor(BotIdentity.of("acme`x|y[bot]")));

    assertTrue(body.endsWith(" Please reply with `/review` or `@acmex|y review` to retry."), body);
    assertEquals(4, body.chars().filter(c -> c == '`').count(), body);
  }

  /** A custom App names itself in the opening of its failure notice. */
  @Test
  void theFailureNoticeOpensWithTheConfiguredName() {
    var body = postedFailureNotice(publisherFor(BotIdentity.of("acme-reviewer[bot]")));

    assertTrue(body.startsWith("⚠️ **Acme-reviewer review could not be completed.**\n\n"), body);
  }

  /**
   * A custom App states a CI hold under its own name, as markdown writes it, behind the marker by
   * which a later round knows the body for its own.
   */
  @ParameterizedTest
  @CsvSource({"acme-reviewer[bot], Acme-reviewer", "acme_[bot], Acme\\_"})
  void aCustomLoginHoldsItsApprovalOnCiUnderItsOwnName(String login, String name) {
    publisherFor(BotIdentity.of(login))
        .postReview(
            ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
                .auth("auth")
                .commitSha("sha2")
                .result(heldOnCi())
                .lineResolver(new DiffLineResolver(Map.of()))
                .build());

    var posted = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewClient)
        .createReview(anyString(), anyString(), eq("o"), eq("r"), eq(1), posted.capture());
    var body = posted.getValue().body();
    assertTrue(
        body.contains(
            ReadBackMarkers.STATUS
                + "\n"
                + name
                + " found no issues in this PR, but some checks are still pending or failed:\n"),
        body);
    assertTrue(FollowUpAnalyzer.isSelfAuthoredStatusBody(body), body);
  }

  /** A custom App names itself in the note above a review body GitHub refused. */
  @Test
  void aCustomLoginNamesItselfAboveARefusedReview() {
    when(reviewClient.createReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), any()))
        .thenThrow(new WebApplicationException(422));

    publisherFor(BotIdentity.of("acme-reviewer[bot]"))
        .postReview(
            ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
                .auth("auth")
                .commitSha("sha2")
                .result(withFinding(ReviewState.COMMENT))
                .lineResolver(new DiffLineResolver(Map.of()))
                .build());

    var posted = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), posted.capture());
    assertTrue(
        posted
            .getValue()
            .body()
            .startsWith(
                """
                <!-- thrillhousebot:refused-review v=1 -->
                ⚠️ GitHub refused the review post, so Acme-reviewer is posting the review as a \
                regular comment instead.

                """),
        posted.getValue().body());
  }

  @Test
  void agentNextStepsAddsHeadMarkerSectionAndProseWhenEnabled() {
    when(agentNextStepsConfig.enabled()).thenReturn(true);
    var head = "abcdef1234567890abcdef1234567890abcdef12";
    var summary = PrSummaryGenerator.SUMMARY_HEADING + "\n\nOverview sentence.";
    var firstReview =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .summaryMarkdown(summary)
            .build();

    publisher.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth",
            "o",
            "r",
            1,
            firstReview,
            false,
            null,
            null,
            head,
            List.of(),
            InlineComments.NONE));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    var text = body.getValue().body();
    assertTrue(text.contains(AgentNextSteps.headMarker(head)));
    assertTrue(text.contains(AgentNextSteps.SECTION_HEADING));
    assertTrue(text.contains("Overview sentence."));
    assertTrue(text.indexOf(AgentNextSteps.SECTION_HEADING) < text.indexOf("Overview sentence."));
  }

  private static final String CLEARING_OPENING = "To clear an item that has no review thread";

  private String publishedSummaryOf(Finding finding, DiffLineResolver lineResolver) {
    var counts =
        ReviewResult.builder(List.of(finding), ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .highCount(1)
            .firstReview(true)
            .build();
    var summary = new PrSummaryGenerator(false).generate(1, 5, 0, List.of(), null, counts);
    var round =
        ReviewResult.builder(List.of(finding), ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .highCount(1)
            .firstReview(true)
            .summaryMarkdown(summary)
            .build();
    publisher.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth",
            "o",
            "r",
            1,
            round,
            false,
            null,
            lineResolver,
            "abcdef1234567890",
            List.of(),
            InlineComments.NONE));
    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    return body.getValue().body();
  }

  // A key finding that gets no thread this round, here because the comment cap leaves it out, is
  // listed in a summary with no double-check list: the summary says how to clear it all the same.
  @Test
  void aSummaryListingAKeyFindingThatGetsNoThreadSaysHowToClearIt() {
    when(reviewConfig.maxReviewComments()).thenReturn(0);
    var capped = new Finding(RiskLevel.HIGH, "src/B.java", 9, "Unchecked cast", "d", null, null);

    var text =
        publishedSummaryOf(capped, new DiffLineResolver(Map.of("src/B.java", "@@ -9 +9 @@\n+x")));

    assertFalse(text.contains("### Things to double-check"), text);
    assertEquals(1, text.split(Pattern.quote(CLEARING_OPENING), -1).length - 1, text);
    assertTrue(text.indexOf(CLEARING_OPENING) > text.indexOf("### Key Findings"), text);
    assertTrue(text.indexOf(CLEARING_OPENING) < text.indexOf(ReadBackMarkers.FOOTER), text);
  }

  // The footer's wording follows the branding settings, so the sentence is placed by the marker
  // the generator writes above the footer, never by the footer's text.
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theClearingInstructionGoesAboveTheFooterWhateverTheBranding(boolean branded) {
    when(reviewConfig.maxReviewComments()).thenReturn(0);
    var capped = new Finding(RiskLevel.HIGH, "src/B.java", 9, "Unchecked cast", "d", null, null);
    var counts =
        ReviewResult.builder(List.of(capped), ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .highCount(1)
            .firstReview(true)
            .build();
    var generator =
        new PrSummaryGenerator(
            false,
            LargePrNudge.DISABLED,
            new SummaryRibbon(true, false),
            new BrandChrome(branded, branded));
    var summary = generator.generate(1, 5, 0, List.of(), null, counts);
    var round =
        ReviewResult.builder(List.of(capped), ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .highCount(1)
            .firstReview(true)
            .summaryMarkdown(summary)
            .build();

    publisher.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth",
            "o",
            "r",
            1,
            round,
            false,
            null,
            new DiffLineResolver(Map.of("src/B.java", "@@ -9 +9 @@\n+x")),
            "abcdef1234567890",
            List.of(),
            InlineComments.NONE));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    var text = body.getValue().body();
    var footer = text.lastIndexOf("\n---\n<sub>");
    assertTrue(footer > 0, text);
    assertTrue(text.indexOf(CLEARING_OPENING) > text.indexOf("### Key Findings"), text);
    assertTrue(text.indexOf(CLEARING_OPENING) < footer, text);
    assertTrue(text.endsWith("</sub>\n"), text);
  }

  // A summary that does not end with the footer, as one built outside the generator may, takes
  // the sentence at its end.
  @Test
  void aSummaryWithoutTheFooterTakesTheInstructionAtItsEnd() {
    when(reviewConfig.maxReviewComments()).thenReturn(0);
    var capped = new Finding(RiskLevel.HIGH, "src/B.java", 9, "Unchecked cast", "d", null, null);
    var round =
        ReviewResult.builder(List.of(capped), ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .highCount(1)
            .firstReview(true)
            .summaryMarkdown(PrSummaryGenerator.SUMMARY_HEADING + "\n\nOverview sentence.")
            .build();

    publisher.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth",
            "o",
            "r",
            1,
            round,
            false,
            null,
            new DiffLineResolver(Map.of("src/B.java", "@@ -9 +9 @@\n+x")),
            "abcdef1234567890",
            List.of(),
            InlineComments.NONE));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    var text = body.getValue().body().strip();
    assertTrue(text.contains("Overview sentence.\n\n" + CLEARING_OPENING), text);
    assertTrue(text.endsWith("Both need write access to the repository."), text);
  }

  // A summary whose last newline was trimmed still ends with its footer, the sentence above it.
  @Test
  void aSummaryTrimmedAtItsEndTakesTheInstructionAboveItsFooter() {
    when(reviewConfig.maxReviewComments()).thenReturn(0);
    var capped = new Finding(RiskLevel.HIGH, "src/B.java", 9, "Unchecked cast", "d", null, null);
    var counts =
        ReviewResult.builder(List.of(capped), ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .highCount(1)
            .firstReview(true)
            .build();
    var trimmed =
        new PrSummaryGenerator(false).generate(1, 5, 0, List.of(), null, counts).stripTrailing();
    var round =
        ReviewResult.builder(List.of(capped), ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .highCount(1)
            .firstReview(true)
            .summaryMarkdown(trimmed)
            .build();

    publisher.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth",
            "o",
            "r",
            1,
            round,
            false,
            null,
            new DiffLineResolver(Map.of("src/B.java", "@@ -9 +9 @@\n+x")),
            "abcdef1234567890",
            List.of(),
            InlineComments.NONE));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    var text = body.getValue().body();
    assertTrue(
        text.contains(
            "Both need write access to the repository.\n\n" + ReadBackMarkers.FOOTER + "\n---\n"),
        text);
    assertTrue(text.endsWith("Reply with `/review` to re-run</sub>"), text);
    assertTrue(text.contains("\n\n" + CLEARING_OPENING), text);
  }

  // The footer's marker is read on a line of its own outside fenced blocks only: a block in the
  // summary can hold that line as text, and the sentence never goes inside it. A summary with no
  // marker outside code gets the sentence at its end.
  @Test
  void theClearingInstructionIsNotPlacedByAFooterMarkerInsideAFencedBlock() {
    when(reviewConfig.maxReviewComments()).thenReturn(0);
    var capped = new Finding(RiskLevel.HIGH, "src/B.java", 9, "Unchecked cast", "d", null, null);
    var fenced = "```text\n" + ReadBackMarkers.FOOTER + "\n```\n";
    var round =
        ReviewResult.builder(List.of(capped), ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .highCount(1)
            .firstReview(true)
            .summaryMarkdown(PrSummaryGenerator.SUMMARY_HEADING + "\n\nThe diagram:\n\n" + fenced)
            .build();

    publisher.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth",
            "o",
            "r",
            1,
            round,
            false,
            null,
            new DiffLineResolver(Map.of("src/B.java", "@@ -9 +9 @@\n+x")),
            "abcdef1234567890",
            List.of(),
            InlineComments.NONE));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    var text = body.getValue().body();
    assertTrue(text.contains(fenced + "\n" + CLEARING_OPENING), text);
    assertTrue(text.endsWith("\n"), text);
  }

  // The other direction: every listed finding is set to get its thread, so nothing is added.
  @Test
  void aSummaryWhoseKeyFindingsAllGetThreadsAddsNoInstruction() {
    when(reviewConfig.maxReviewComments()).thenReturn(10);
    var threaded = new Finding(RiskLevel.HIGH, "src/B.java", 9, "Unchecked cast", "d", null, null);

    var text =
        publishedSummaryOf(threaded, new DiffLineResolver(Map.of("src/B.java", "@@ -9 +9 @@\n+x")));

    assertTrue(text.contains("Unchecked cast"), text);
    assertFalse(text.contains(CLEARING_OPENING), text);
  }

  // The agent block already gives the resolved and declined comments, so the summary gives them
  // once per comment: the double-check list's sentence is left out when the block is there.
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theSummaryGivesTheClearingCommentOnceWithOrWithoutTheAgentBlock(boolean agentBlock) {
    when(agentNextStepsConfig.enabled()).thenReturn(agentBlock);
    var doubtful =
        new Finding(RiskLevel.LOW, Confidence.LOW, "src/B.java", 9, "Check me", "d", null, null);
    var counts =
        ReviewResult.builder(List.of(doubtful), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .lowCount(1)
            .firstReview(true)
            .build();
    var summary = new PrSummaryGenerator(false).generate(1, 5, 0, List.of(), null, counts);
    var round =
        ReviewResult.builder(List.of(doubtful), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .lowCount(1)
            .firstReview(true)
            .summaryMarkdown(summary)
            .build();

    publisher.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth",
            "o",
            "r",
            1,
            round,
            false,
            null,
            null,
            "abcdef1234567890",
            List.of(),
            InlineComments.NONE));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    var text = body.getValue().body();
    assertTrue(summary.contains("To clear an item that has no review thread"), summary);
    assertEquals(
        1, text.split(Pattern.quote(" resolved <path>:<line> — <title>`"), -1).length - 1, text);
    assertEquals(agentBlock, text.contains(AgentNextSteps.SECTION_HEADING), text);
    assertEquals(!agentBlock, text.contains("To clear an item that has no review thread"), text);
    assertTrue(text.contains("Check me"), text);
    assertFalse(text.contains("\n\n\n\n</details>"), text);
  }

  @Test
  void agentNextStepsOnTheReviewRequestPathNamesTheHeadAndKeepsCommandHintsVerbatim() {
    when(agentNextStepsConfig.enabled()).thenReturn(true);
    var req =
        ReviewOrchestrator.ReviewRequest.builder("o", "r", 1)
            .commitSha("abcdef1234567890abcdef1234567890abcdef12")
            .prTitle("t")
            .prDescription("")
            .baseSha("base")
            .defaultBranch("main")
            .installationId(9L)
            .repositoryId(TestScopes.REPOSITORY_ID)
            .build();
    var doubleCheck =
        new Finding(RiskLevel.LOW, Confidence.LOW, "src/B.java", 9, "Check me", "d", null, null);
    var result =
        ReviewResult.builder(List.of(doubleCheck), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .lowCount(1)
            .highestRisk(RiskLevel.LOW)
            .firstReview(true)
            .summaryMarkdown(PrSummaryGenerator.SUMMARY_HEADING + "\n\nOverview sentence.")
            .build();

    publisher.publishSummary("auth", req, result, null, List.of(), InlineComments.NONE);

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    var text = body.getValue().body();
    assertTrue(text.contains("**Head:** `abcdef1`"), text);
    assertTrue(text.contains("- @thrillhousebot resolved `src/B.java:9` — Check me\n"), text);
    assertTrue(text.contains("- `/review` or @thrillhousebot review — "), text);
    assertTrue(
        text.contains("- `@thrillhousebot resolved <path>:<line> — <title>` — mark a finding"),
        text);
  }

  @Test
  void agentNextStepsReadsPriorHeadFromTheLatestSummaryAmongManyComments() {
    when(agentNextStepsConfig.enabled()).thenReturn(true);
    var priorHead = "aaaabbbbccccddddeeeeaaaabbbbccccddddeeeeaaaa0001";
    var newHead = "aaaabbbbccccddddeeeeaaaabbbbccccddddeeeeaaaa0002";
    var priorSummary =
        PrSummaryGenerator.SUMMARY_MARKER
            + "\n"
            + AgentNextSteps.headMarker(priorHead)
            + "\n"
            + EMPTY_MANIFEST
            + "\n"
            + PrSummaryGenerator.SUMMARY_HEADING;
    var comments = new java.util.ArrayList<GitHubCommentClient.IssueComment>();
    for (int i = 0; i < 50; i++) {
      comments.add(IssueComments.of(i, "noise " + i, null));
    }
    comments.add(IssueComments.of(99L, priorSummary, BOT));
    when(commentClient.listComments(anyString(), anyString(), anyString(), anyString(), anyInt()))
        .thenReturn(comments);

    var followUp =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .summaryMarkdown(PrSummaryGenerator.SUMMARY_HEADING + "\n\nAfter.")
            .build();

    publisher.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth",
            "o",
            "r",
            1,
            followUp,
            false,
            null,
            null,
            newHead,
            List.of(),
            InlineComments.NONE));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .updateComment(anyString(), anyString(), anyString(), anyString(), eq(99L), body.capture());
    assertTrue(body.getValue().body().contains("new since last summary"));
    verify(commentClient, times(1)).listComments(anyString(), anyString(), eq("o"), eq("r"), eq(1));
    verify(commentClient, never())
        .listCommentsPageOnce(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt(), anyInt());
  }

  @Test
  void agentNextStepsKeepsThePriorHeadWhenForceSummaryReposts() {
    when(agentNextStepsConfig.enabled()).thenReturn(true);
    var priorHead = "aaaabbbbccccddddeeeeaaaabbbbccccddddeeeeaaaa0001";
    var newHead = "aaaabbbbccccddddeeeeaaaabbbbccccddddeeeeaaaa0002";
    var priorSummary =
        PrSummaryGenerator.SUMMARY_MARKER
            + "\n"
            + AgentNextSteps.headMarker(priorHead)
            + "\n"
            + EMPTY_MANIFEST
            + "\n"
            + PrSummaryGenerator.SUMMARY_HEADING;
    when(commentClient.listComments(anyString(), anyString(), anyString(), anyString(), anyInt()))
        .thenReturn(List.of(IssueComments.of(99L, priorSummary, BOT)));

    var followUp =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .summaryMarkdown(PrSummaryGenerator.SUMMARY_HEADING + "\n\nAfter.")
            .build();

    publisher.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth",
            "o",
            "r",
            1,
            followUp,
            true,
            null,
            null,
            newHead,
            List.of(),
            InlineComments.NONE));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    assertTrue(body.getValue().body().contains("new since last summary"));
    verify(commentClient, times(1)).listComments(anyString(), anyString(), eq("o"), eq("r"), eq(1));
  }

  @Test
  void theSummaryCarriesTheOpenFindingsManifestBetweenTheMarkerAndTheProse() {
    when(reviewConfig.maxReviewComments()).thenReturn(10);
    var open =
        new Finding(RiskLevel.HIGH, Confidence.HIGH, "src/A.java", 12, "NPE", "d", null, null);
    var result =
        ReviewResult.builder(List.of(open), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .highCount(1)
            .highestRisk(RiskLevel.HIGH)
            .firstReview(true)
            .summaryMarkdown("summary")
            .build();

    assertTrue(
        publisher
            .publishSummary(SummaryRequests.of("auth", "o", "r", 1, result, false))
            .standsIn());

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    var lines = body.getValue().body().lines().toList();
    assertEquals(PrSummaryGenerator.SUMMARY_MARKER, lines.get(0));
    assertEquals(
        "<!-- thrillhousebot:findings v=1 [{\"key\":\""
            + SuggestionFormatter.findingKey("src/A.java", 12, "NPE")
            + "\",\"file\":\"src/A.java\",\"line\":12,\"risk\":\"high\",\"confidence\":\"high\","
            + "\"status\":\"open\",\"thread\":true,\"hasSuggestion\":false,\"carried\":false}]"
            + " -->",
        lines.get(1));
    assertEquals("summary", lines.get(2));
    assertTrue(ReviewContextLoader.isBotSummaryComment(body.getValue().body()));
  }

  private void existingComments(GitHubCommentClient.IssueComment... comments) {
    when(commentClient.listComments(anyString(), anyString(), anyString(), anyString(), anyInt()))
        .thenReturn(List.of(comments));
  }

  @Test
  void firstRoundPostsTheSummaryWithTheMarkerOnItsFirstLine() {
    var firstReview =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .summaryMarkdown("summary")
            .build();

    assertTrue(
        publisher
            .publishSummary(SummaryRequests.of("auth", "o", "r", 1, firstReview, false))
            .standsIn());

    // The first round already knows there is no summary to edit (that is what makes it the first),
    // so it posts without listing the conversation.
    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    assertEquals(posted("summary"), body.getValue().body());
    assertTrue(ReviewContextLoader.isBotSummaryComment(body.getValue().body()));
    verify(commentClient, never())
        .listComments(anyString(), anyString(), anyString(), anyString(), anyInt());
  }

  @Test
  void secondRoundEditsTheExistingSummaryInPlace() {
    // #868: a follow-up round used to leave the first round's summary standing, stale. It now
    // rewrites that comment with the current round's render, marker included, and posts nothing.
    existingComments(
        IssueComments.of(5L, posted(ReviewResult.truncationNotice(3) + "round one"), BOT));

    // An ordinary follow-up's edit notifies nobody, so it does not stand in for the round's
    // outcome: the review and the delta comment still post.
    assertFalse(
        publisher
            .publishSummary(SummaryRequests.of("auth", "o", "r", 1, RESOLVED_FOLLOW_UP, false))
            .standsIn());

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .updateComment(anyString(), anyString(), eq("o"), eq("r"), eq(5L), body.capture());
    // The whole body is replaced: the earlier round's truncation banner does not survive an edit
    // whose own round was not truncated.
    assertEquals(posted("summary"), body.getValue().body());
    verify(commentClient, never())
        .createComment(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
  }

  @Test
  void followUpFindsASummaryPostedBeforeTheMarkerExistedByItsHeading() {
    existingComments(
        IssueComments.of(
            8L, PrSummaryGenerator.SUMMARY_HEADING + "\n\nposted by an older version", BOT));

    publisher.publishSummary(SummaryRequests.of("auth", "o", "r", 1, RESOLVED_FOLLOW_UP, false));

    verify(commentClient)
        .updateComment(anyString(), anyString(), anyString(), anyString(), eq(8L), any());
    verify(commentClient, never())
        .createComment(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
  }

  @Test
  void followUpPostsAFreshSummaryWhenTheMarkedCommentWasDeleted() {
    // Only the delta comment and a maintainer's reply are left: neither is the summary.
    existingComments(
        IssueComments.of(3L, FollowUpDeltaSummary.DELTA_HEADING + "\n\n- counts", BOT),
        IssueComments.of(
            4L, posted("quoted"), new GitHubReviewClient.ReviewResponse.User("maintainer")));

    assertFalse(
        publisher
            .publishSummary(SummaryRequests.of("auth", "o", "r", 1, RESOLVED_FOLLOW_UP, false))
            .standsIn());

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    assertEquals(posted("summary"), body.getValue().body());
    verify(commentClient, never())
        .updateComment(anyString(), anyString(), anyString(), anyString(), anyLong(), any());
  }

  @Test
  void refusedEditFallsBackToPostingANewSummary() {
    existingComments(IssueComments.of(5L, posted("round one"), BOT));
    when(commentClient.updateComment(
            anyString(), anyString(), anyString(), anyString(), anyLong(), any()))
        .thenThrow(new WebApplicationException(404));

    // A failed edit must not cost the pull request its current summary.
    assertFalse(
        publisher
            .publishSummary(SummaryRequests.of("auth", "o", "r", 1, RESOLVED_FOLLOW_UP, false))
            .standsIn());

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    assertEquals(posted("summary"), body.getValue().body());
  }

  /**
   * #1799: a 5xx or a timeout does not say the edit failed to land, and a throttle or a refused
   * payload refused the edit, not the comment, which is still on the pull request and still the
   * bot's to edit. Posting the summary again would leave two summaries.
   */
  @ParameterizedTest
  @MethodSource("editFailuresThatLeaveTheComment")
  void anEditThatFailsWhileTheCommentStaysEditablePostsNoSecondSummary(RuntimeException failure) {
    existingComments(IssueComments.of(5L, posted("round one"), BOT));
    when(commentClient.updateComment(
            anyString(), anyString(), anyString(), anyString(), anyLong(), any()))
        .thenThrow(failure);

    var summary = SummaryRequests.of("auth", "o", "r", 1, RESOLVED_FOLLOW_UP, false);

    var thrown = assertThrows(RuntimeException.class, () -> publisher.publishSummary(summary));

    assertSame(failure, thrown);
    verify(commentClient, never())
        .createComment(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
  }

  static Stream<RuntimeException> editFailuresThatLeaveTheComment() {
    return Stream.of(
        // A throttle the retry gave up on, or one a spent budget did not repeat: the comment is
        // still there, so a new one would be a second summary.
        new WebApplicationException(
            Response.status(429).entity("{\"message\":\"API rate limit exceeded\"}").build()),
        new WebApplicationException(
            Response.status(403)
                .header("Retry-After", "60")
                .entity("{\"message\":\"You have exceeded a secondary rate limit.\"}")
                .build()),
        new WebApplicationException(422),
        new WebApplicationException(Response.status(500).build()),
        new WebApplicationException(
            Response.status(500).entity("{\"message\":\"Server Error\"}").build()),
        new WebApplicationException(502),
        new WebApplicationException(503),
        new WebApplicationException(504),
        new ProcessingException("timed out"));
  }

  /**
   * A comment the bot can no longer edit gets the summary posted fresh: one that is gone (404,
   * 410), or one GitHub refuses the bot for want of permission, such as a summary another of its
   * configured logins posted (a 403 that is not a rate limit). Otherwise every later round would
   * find the same comment and fail on it.
   */
  @ParameterizedTest
  @MethodSource("editFailuresThatLeaveNoEditableComment")
  void anEditOfACommentTheBotCannotEditFallsBackToANewSummary(RuntimeException failure) {
    existingComments(IssueComments.of(5L, posted("round one"), BOT));
    when(commentClient.updateComment(
            anyString(), anyString(), anyString(), anyString(), anyLong(), any()))
        .thenThrow(failure);

    publisher.publishSummary(SummaryRequests.of("auth", "o", "r", 1, RESOLVED_FOLLOW_UP, false));

    verify(commentClient).createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), any());
  }

  static Stream<RuntimeException> editFailuresThatLeaveNoEditableComment() {
    return Stream.of(
        new WebApplicationException(404),
        new WebApplicationException(410),
        new WebApplicationException(
            Response.status(403)
                .entity("{\"message\":\"Resource not accessible by integration\"}")
                .build()));
  }

  /**
   * #1799: the round whose summary write failed says so in its review, whichever body it posts,
   * since the summary comment on the pull request still describes another head.
   */
  @Test
  void aReviewWhoseSummaryWasNotUpdatedSaysSo() {
    var approve =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE)).build();
    var comment =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .previousStatuses(
                List.of(new ReviewResult.PreviousFindingStatus(1, "unresolved", "still there")))
            .build();

    for (var round : List.of(approve, comment)) {
      publisher.postReview(
          ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
              .auth("auth")
              .commitSha("sha")
              .result(round)
              .lineResolver(new DiffLineResolver(Map.of(), Set.of()))
              .summaryNotUpdated(true)
              .build());
    }

    var bodies = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewClient, times(2))
        .createReview(anyString(), anyString(), eq("o"), eq("r"), eq(1), bodies.capture());
    for (var review : bodies.getAllValues()) {
      // A failed read, a failed write and a failure inside the bot all leave the summary as it was,
      // so the sentence claims none of them.
      assertTrue(
          review
              .body()
              .contains(
                  "> ⚠️ **The summary comment could not be updated for this head.** Its counts and"
                      + " lists may be missing or out of date."),
          review.body());
    }
  }

  /** The notice is one line, and ends a paragraph like the other notices it is joined with. */
  @Test
  void theSummaryNoticeIsOneLineEndingItsParagraph() {
    String notice = ReviewPublisher.SUMMARY_NOT_UPDATED_NOTICE;
    String line = notice.substring(0, notice.length() - 2);
    assertTrue(notice.endsWith("\n\n"), notice);
    assertFalse(line.contains("\n"), notice);
    assertTrue(line.startsWith("> ⚠️ **"), notice);
    assertTrue(line.endsWith("may be missing or out of date."), notice);
  }

  @Test
  void aReviewWhoseSummaryWasWrittenSaysNothingAboutIt() {
    publisher.postReview(
        ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
            .auth("auth")
            .commitSha("sha")
            .result(
                ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
                    .build())
            .lineResolver(new DiffLineResolver(Map.of(), Set.of()))
            .build());

    var body = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewClient)
        .createReview(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    assertFalse(body.getValue().body().contains("summary comment could not be updated"));
  }

  @Test
  void followUpThatRendersTheSameSummarySpendsNoWrite() {
    existingComments(IssueComments.of(5L, posted("summary"), BOT));

    assertFalse(
        publisher
            .publishSummary(SummaryRequests.of("auth", "o", "r", 1, RESOLVED_FOLLOW_UP, false))
            .standsIn());

    verify(commentClient, never())
        .updateComment(anyString(), anyString(), anyString(), anyString(), anyLong(), any());
    verify(commentClient, never())
        .createComment(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
  }

  @Test
  void theOpenFindingsHandedOutAreTheOnesTheSummaryManifestLists() {
    when(reviewConfig.maxReviewComments()).thenReturn(10);
    var finding =
        new Finding(RiskLevel.HIGH, Confidence.HIGH, "src/A.java", 12, "NPE", "d", null, null);
    var firstReview =
        ReviewResult.builder(List.of(finding), ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .highCount(1)
            .highestRisk(RiskLevel.HIGH)
            .firstReview(true)
            .summaryMarkdown("summary")
            .build();

    publisher.publishSummary(SummaryRequests.of("auth", "o", "r", 1, firstReview, false));
    var open =
        ManifestThreads.openFindings(
            firstReview,
            new ManifestThreads.PostedThreads(
                Set.of(SuggestionFormatter.findingKey("src/A.java", 12, "NPE"))),
            BlockingStrictness.BALANCED,
            carried -> ManifestThreads.Presence.ABSENT);

    var posted = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(
            anyString(), anyString(), anyString(), anyString(), anyInt(), posted.capture());
    assertEquals(0, open.omitted());
    assertTrue(open.entries().contains("\"file\":\"src/A.java\""));
    assertTrue(
        posted
            .getValue()
            .body()
            .contains("<!-- thrillhousebot:findings v=1 " + open.entries() + " -->"));
  }

  @Test
  void followUpWithNoSummaryToPostTouchesNothing() {
    var blank =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .summaryMarkdown(" ")
            .build();

    assertFalse(
        publisher.publishSummary(SummaryRequests.of("auth", "o", "r", 1, blank, false)).standsIn());

    verify(commentClient, never())
        .listComments(anyString(), anyString(), anyString(), anyString(), anyInt());
  }

  @Test
  void followUpDeltaIsAbsentWhenTheFeatureIsOff() {
    followUpSummaryEnabled(false);
    assertEquals(
        "",
        publisher.followUpDeltaSection(
            RESOLVED_FOLLOW_UP, false, List.of(), new DiffLineResolver(Map.of())));
  }

  @Test
  void followUpDeltaRendersCountsAndNamesWithoutPostingAComment() {
    followUpSummaryEnabled(true);
    var body =
        publisher.followUpDeltaSection(
            RESOLVED_FOLLOW_UP,
            false,
            List.of(THREADLESS_PREVIOUS),
            new DiffLineResolver(Map.of()));
    assertTrue(
        body.startsWith(
            ReadBackMarkers.PREVIOUS_START + "\n" + FollowUpDeltaSummary.BRANDED_DELTA_HEADING),
        body);
    assertTrue(body.contains("**Previous findings resolved:** 1"), body);
    assertTrue(body.contains("src/main/java/A.java:42") && body.contains("Unbounded retry"), body);
    verify(commentClient, never())
        .createComment(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
  }

  @Test
  void followUpDeltaFallsBackToPlainHeadingWhenBrandingIconIsDisabled() {
    followUpSummaryEnabled(true);
    var branding = mock(ThrillhouseConfig.BrandingConfig.class);
    when(reviewConfig.branding()).thenReturn(branding);
    when(branding.iconEnabled()).thenReturn(false);
    var body =
        publisher.followUpDeltaSection(
            RESOLVED_FOLLOW_UP, false, List.of(THREADLESS_PREVIOUS), null);
    assertTrue(
        body.startsWith(ReadBackMarkers.PREVIOUS_START + "\n" + FollowUpDeltaSummary.DELTA_HEADING),
        body);
  }

  @Test
  void followUpDeltaIsAbsentWhenNothingMoved() {
    followUpSummaryEnabled(true);
    var stalled =
        followUpResult(List.of(new ReviewResult.PreviousFindingStatus(1, "unresolved", "still")));
    assertEquals(
        "",
        publisher.followUpDeltaSection(stalled, false, List.of(), new DiffLineResolver(Map.of())));
  }

  @Test
  void firstReviewDoesNotGainAFollowUpDeltaEvenWhenSummaryFailed() {
    followUpSummaryEnabled(true);
    var firstReview =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .summaryMarkdown("summary")
            .previousStatuses(
                List.of(new ReviewResult.PreviousFindingStatus(1, "resolved", "fixed")))
            .build();
    assertEquals(
        "",
        publisher.followUpDeltaSection(
            firstReview, false, List.of(), new DiffLineResolver(Map.of())));
  }

  @Test
  void successfulSummaryCommandDoesNotGainAFollowUpDelta() {
    followUpSummaryEnabled(true);
    assertEquals(
        "",
        publisher.followUpDeltaSection(
            RESOLVED_FOLLOW_UP, true, List.of(), new DiffLineResolver(Map.of())));
  }

  /**
   * The threadless finding of #712: raised in an earlier round, published with no inline thread of
   * its own, and closed this round by an {@code @thrillhousebot resolved} directive.
   */
  private static final ReviewResponse.Finding THREADLESS_PREVIOUS =
      ReviewResponse.Finding.builder()
          .risk("high")
          .file("src/main/java/A.java")
          .line(42)
          .title("Unbounded retry")
          .description("d")
          .build();

  @Test
  void clearedThreadlessFindingIsNamedOnTheReviewBodyADefaultInstallPosts() {
    // #737: #714 shipped two naming surfaces and a default install reaches neither for the case it
    // called worst. The delta comment that names closures is opt-in and defaults off, and the other
    // surface is a reply on the closed finding's thread — which a threadless finding (#712) does
    // not have, and that is exactly the finding a clearing directive is the only way to close
    // (#709). So the round closed it and nothing anywhere said what closed. The review body is
    // behind no flag and posts on this round regardless, so it carries the names.
    followUpSummaryEnabled(false);
    var req =
        ReviewOrchestrator.ReviewRequest.builder("o", "r", 1)
            .commitSha("sha")
            .prTitle("t")
            .prDescription("")
            .baseSha("base")
            .defaultBranch("main")
            .installationId(9L)
            .repositoryId(TestScopes.REPOSITORY_ID)
            .build();
    // A thread exists on the PR, just not for this finding — so the reply surface is skipped for
    // being unmatched, not for the PR having no inline comments at all.
    var otherThread =
        List.of(
            GitHubReviewClient.PullRequestComment.builder(5L)
                .path("src/main/java/B.java")
                .body("unrelated")
                .user(new GitHubReviewClient.ReviewResponse.User("thrillhousebot"))
                .build());

    var delta =
        publisher.followUpDeltaSection(
            RESOLVED_FOLLOW_UP,
            false,
            List.of(THREADLESS_PREVIOUS),
            new DiffLineResolver(Map.of()));
    publisher.resolveAddressedThreads(
        "auth",
        req,
        new AddressedThreads.Closes(
            List.of(THREADLESS_PREVIOUS),
            new InlineComments(otherThread, true),
            RESOLVED_FOLLOW_UP.previousStatuses(),
            List.of(),
            Set.of()));
    publisher.postReview(
        ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
            .auth("auth")
            .commitSha("sha")
            .result(RESOLVED_FOLLOW_UP)
            .lineResolver(new DiffLineResolver(Map.of()))
            .previousFindings(List.of(THREADLESS_PREVIOUS))
            .build());

    // Neither of #714's surfaces reaches this maintainer: no delta comment, no thread reply.
    assertTrue(delta.isEmpty());
    verify(commentClient, never())
        .createComment(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
    verify(reviewClient, never())
        .replyToReviewComment(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong(), any());
    var review = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewClient)
        .createReview(anyString(), anyString(), eq("o"), eq("r"), eq(1), review.capture());
    var body = review.getValue().body();
    assertTrue(body.contains("ThrillhouseBot closed 1 previous finding(s) this round:"), body);
    assertTrue(body.contains("- `src/main/java/A.java:42` — Unbounded retry"), body);
  }

  @Test
  void summaryOnlyRerunStillPostsWhenASupersededFindingClosedEarlier() {
    when(config.review()).thenReturn(reviewConfig);
    when(config.github()).thenReturn(githubConfig);
    when(githubConfig.writeRetryBudget()).thenReturn(Duration.ofMinutes(5));
    var bot = new GitHubReviewClient.ReviewResponse.User("thrillhousebot");
    var prior =
        GitHubReviewClient.ReviewResponse.builder(1L)
            .body("")
            .state("APPROVED")
            .commitId("sha1")
            .user(bot)
            .build();
    when(reviewClient.createReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), any()))
        .thenReturn(
            GitHubReviewClient.ReviewResponse.builder(2L)
                .body("")
                .state("APPROVE")
                .commitId("sha1")
                .user(bot)
                .build());
    publisher.postReview(
        ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
            .auth("auth")
            .commitSha("sha1")
            .result(SUPERSEDED_RESULT)
            .lineResolver(new DiffLineResolver(Map.of()))
            .summaryPosted(true)
            .priorReviews(List.of(prior))
            .build());

    verify(reviewClient)
        .createReview(anyString(), anyString(), anyString(), anyString(), eq(1), any());
  }

  @Test
  void summaryOnlyRerunSkipsReviewWhenBotAlreadyApprovedThisHead() {
    when(config.review()).thenReturn(reviewConfig);
    when(config.github()).thenReturn(githubConfig);
    when(githubConfig.writeRetryBudget()).thenReturn(Duration.ofMinutes(5));
    var bot = new GitHubReviewClient.ReviewResponse.User("thrillhousebot");
    var prior =
        GitHubReviewClient.ReviewResponse.builder(1L)
            .body("")
            .state("APPROVED")
            .commitId("sha1")
            .user(bot)
            .build();
    var clean =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .summaryMarkdown("summary")
            .build();
    publisher.postReview(
        ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
            .auth("auth")
            .commitSha("sha1")
            .result(clean)
            .lineResolver(new DiffLineResolver(Map.of()))
            .summaryPosted(true)
            .priorReviews(List.of(prior))
            .build());

    verify(reviewClient, never())
        .createReview(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
    verify(reviewClient, never())
        .createPendingReview(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
  }

  private static final String BOT_LOGIN = "thrillhousebot";

  private static GitHubReviewClient.ReviewResponse review(
      long id, String state, String commitSha, String login) {
    return GitHubReviewClient.ReviewResponse.builder(id)
        .body("")
        .state(state)
        .commitId(commitSha)
        .user(login == null ? null : new GitHubReviewClient.ReviewResponse.User(login))
        .build();
  }

  /** A follow-up with no new findings whose approval pending CI holds back. */
  private static ReviewResult heldOnCi() {
    return ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
        .summaryMarkdown("summary")
        .offendingCiChecks(List.of(new ReviewResult.CiCheck("build", "check-run", "pending", null)))
        .build();
  }

  private static ReviewResult withFinding(ReviewState state) {
    var finding =
        new Finding(RiskLevel.HIGH, "src/A.java", 3, "Missing null check", "desc", null, null);
    return ReviewResult.builder(List.of(finding), ReviewResult.Verdict.of(state))
        .highCount(1)
        .highestRisk(RiskLevel.HIGH)
        .summaryMarkdown("summary")
        .build();
  }

  private void post(
      String headSha, ReviewResult result, List<GitHubReviewClient.ReviewResponse> priorReviews) {
    publisher.postReview(
        ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
            .auth("auth")
            .commitSha(headSha)
            .result(result)
            .lineResolver(new DiffLineResolver(Map.of()))
            .priorReviews(priorReviews)
            .build());
  }

  private void verifyDismissed(long reviewId, String headSha) {
    verify(reviewClient)
        .dismissReview(
            "auth",
            "application/vnd.github+json",
            "o",
            "r",
            1,
            reviewId,
            ApprovalWithdrawals.approvalWithdrawnMessage(BotIdentity.of(BOT_LOGIN), headSha));
  }

  private void verifyNothingDismissed() {
    verify(reviewClient, never())
        .dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong(), anyString());
  }

  private String postedReviewEvent() {
    var posted = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewClient)
        .createReview(anyString(), anyString(), eq("o"), eq("r"), eq(1), posted.capture());
    return posted.getValue().event();
  }

  @Test
  void roundOnANewHeadThatDoesNotApproveDismissesTheBotsEarlierApproval() {
    post("sha2", heldOnCi(), List.of(review(1L, "APPROVED", "sha1", BOT_LOGIN)));

    var order = org.mockito.Mockito.inOrder(reviewClient);
    order
        .verify(reviewClient)
        .dismissReview(
            "auth",
            "application/vnd.github+json",
            "o",
            "r",
            1,
            1L,
            ApprovalWithdrawals.approvalWithdrawnMessage(BotIdentity.of(BOT_LOGIN), "sha2"));
    order
        .verify(reviewClient)
        .createReview(anyString(), anyString(), eq("o"), eq("r"), eq(1), any());
    assertEquals("COMMENT", postedReviewEvent());
  }

  @Test
  void roundThatRequestsChangesDismissesTheBotsEarlierApproval() {
    post(
        "sha2",
        withFinding(ReviewState.REQUEST_CHANGES),
        List.of(review(1L, "APPROVED", "sha1", BOT_LOGIN)));

    verifyDismissed(1L, "sha2");
    assertEquals("REQUEST_CHANGES", postedReviewEvent());
  }

  @Test
  void roundThatDoesNotApproveDismissesAnApprovalOfTheSameHead() {
    post("sha1", heldOnCi(), List.of(review(1L, "APPROVED", "sha1", BOT_LOGIN)));

    verifyDismissed(1L, "sha1");
  }

  @Test
  void approvalBehindALaterCommentReviewIsStillDismissed() {
    // GitHub goes on counting an approval after the same author comments, so the approval is the
    // review to withdraw even though it is no longer the bot's latest one.
    post(
        "sha3",
        heldOnCi(),
        List.of(
            review(1L, "APPROVED", "sha1", BOT_LOGIN), review(2L, "COMMENTED", "sha2", BOT_LOGIN)));

    verifyDismissed(1L, "sha3");
  }

  @Test
  void everyStandingBotApprovalIsDismissedNewestFirst() {
    post(
        "sha3",
        heldOnCi(),
        List.of(
            review(1L, "APPROVED", "sha1", BOT_LOGIN), review(2L, "APPROVED", "sha2", BOT_LOGIN)));

    var order = org.mockito.Mockito.inOrder(reviewClient);
    order
        .verify(reviewClient)
        .dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), eq(2L), anyString());
    order
        .verify(reviewClient)
        .dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), eq(1L), anyString());
  }

  @Test
  void roundThatApprovesAgainKeepsTheEarlierApproval() {
    var approving =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .summaryMarkdown("summary")
            .build();

    post("sha2", approving, List.of(review(1L, "APPROVED", "sha1", BOT_LOGIN)));

    verifyNothingDismissed();
    assertEquals("APPROVE", postedReviewEvent());
  }

  @Test
  void roundWithFindingsDismissesWhateverItsVerdictBecauseItPostsNoApproval() {
    // A round with findings posts COMMENT, so even one carrying an APPROVE verdict (the verdict
    // builder never pairs the two) leaves no approving review for the head.
    post(
        "sha2",
        withFinding(ReviewState.APPROVE),
        List.of(review(1L, "APPROVED", "sha1", BOT_LOGIN)));

    verifyDismissed(1L, "sha2");
    assertEquals("COMMENT", postedReviewEvent());
  }

  @Test
  void onlyTheBotsOwnStandingApprovalIsEverDismissed() {
    post(
        "sha2",
        heldOnCi(),
        List.of(
            review(8L, "APPROVED", "sha1", BOT_LOGIN),
            review(1L, "APPROVED", "sha1", "maintainer"),
            review(2L, "APPROVED", "sha1", "another-app[bot]"),
            // A review from a since-deleted account serializes as user:null.
            review(3L, "APPROVED", "sha1", null),
            review(4L, "DISMISSED", "sha1", BOT_LOGIN),
            review(5L, "COMMENTED", "sha1", BOT_LOGIN),
            review(6L, "CHANGES_REQUESTED", "sha1", BOT_LOGIN),
            review(7L, "PENDING", "sha1", BOT_LOGIN)));

    verify(reviewClient, times(1))
        .dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong(), anyString());
    verifyDismissed(8L, "sha2");
    assertEquals("COMMENT", postedReviewEvent());
  }

  @Test
  void refusedDismissalStillPostsTheReviewAndStopsAsking() {
    when(reviewClient.dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong(), anyString()))
        .thenThrow(new WebApplicationException(403));

    post(
        "sha3",
        heldOnCi(),
        List.of(
            review(1L, "APPROVED", "sha1", BOT_LOGIN), review(2L, "APPROVED", "sha2", BOT_LOGIN)));

    // The newest approval is tried first; the refusal would meet the older one too.
    verify(reviewClient, times(1))
        .dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong(), anyString());
    verifyDismissed(2L, "sha3");
    assertEquals("COMMENT", postedReviewEvent());
  }

  @Test
  void dismissalThatFailsWithoutAnAnswerStillPostsTheReview() {
    when(reviewClient.dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong(), anyString()))
        .thenThrow(new jakarta.ws.rs.ProcessingException("read timed out"));

    post(
        "sha2",
        withFinding(ReviewState.REQUEST_CHANGES),
        List.of(review(1L, "APPROVED", "sha1", BOT_LOGIN)));

    verifyDismissed(1L, "sha2");
    assertEquals("REQUEST_CHANGES", postedReviewEvent());
  }

  @Test
  void firstRoundHeldOnCiThatPostsNoReviewStillDismissesTheEarlierApproval() {
    // The summary comment stands in for this round's review, so nothing else would withdraw it.
    var firstRoundHeldOnCi =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .summaryMarkdown("summary")
            .offendingCiChecks(
                List.of(new ReviewResult.CiCheck("build", "check-run", "pending", null)))
            .build();

    publisher.postReview(
        ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
            .auth("auth")
            .commitSha("sha2")
            .result(firstRoundHeldOnCi)
            .lineResolver(new DiffLineResolver(Map.of()))
            .summaryPosted(true)
            .priorReviews(List.of(review(1L, "APPROVED", "sha1", BOT_LOGIN)))
            .build());

    verifyDismissed(1L, "sha2");
    verify(reviewClient, never())
        .createReview(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
  }

  @Test
  void dismissalThatFailsWithoutAnAnswerStillTriesTheOlderApprovals() {
    when(reviewClient.dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), eq(2L), anyString()))
        .thenThrow(new jakarta.ws.rs.ProcessingException("read timed out"));

    post(
        "sha3",
        heldOnCi(),
        List.of(
            review(1L, "APPROVED", "sha1", BOT_LOGIN), review(2L, "APPROVED", "sha2", BOT_LOGIN)));

    // A timeout says nothing about the next call, so the older approval is not left counting.
    verifyDismissed(2L, "sha3");
    verifyDismissed(1L, "sha3");
    assertEquals("COMMENT", postedReviewEvent());
  }

  @Test
  void dismissalMetByAServerErrorStillTriesTheOlderApprovals() {
    when(reviewClient.dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), eq(2L), anyString()))
        .thenThrow(new WebApplicationException(502));

    post(
        "sha3",
        heldOnCi(),
        List.of(
            review(1L, "APPROVED", "sha1", BOT_LOGIN), review(2L, "APPROVED", "sha2", BOT_LOGIN)));

    verifyDismissed(1L, "sha3");
  }

  /** GitHub's answers to a dismissal that say nothing about the App's right to dismiss here. */
  private static Stream<Arguments> answersThatAreNotAPermissionRefusal() {
    return Stream.of(
        Arguments.of("404, the review is gone", Response.status(404).build()),
        Arguments.of("422, the review was already dismissed", Response.status(422).build()),
        Arguments.of("429, the retries did not outlast the throttle", Response.status(429).build()),
        Arguments.of(
            "403 with Retry-After, a secondary rate limit",
            Response.status(403).header("Retry-After", "60").build()),
        Arguments.of(
            "403 with no rate limit left, the primary rate limit",
            Response.status(403).header("x-ratelimit-remaining", "0").build()),
        Arguments.of(
            "403 worded as a secondary rate limit",
            Response.status(403)
                .entity("{\"message\":\"You have exceeded a secondary rate limit.\"}")
                .build()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("answersThatAreNotAPermissionRefusal")
  void dismissalMetByAnAnswerAboutOneCallStillTriesTheOlderApprovals(
      String answer, Response response) {
    when(reviewClient.dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), eq(2L), anyString()))
        .thenThrow(new WebApplicationException(response));

    try (var log = CapturedLog.of(ApprovalWithdrawals.class)) {
      post(
          "sha3",
          heldOnCi(),
          List.of(
              review(1L, "APPROVED", "sha1", BOT_LOGIN),
              review(2L, "APPROVED", "sha2", BOT_LOGIN)));

      verifyDismissed(2L, "sha3");
      verifyDismissed(1L, "sha3");
      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      assertTrue(warnings.getFirst().contains("older approvals are still tried"), answer);
      assertFalse(warnings.getFirst().contains("Pull requests: write"), answer);
    }
    assertEquals("COMMENT", postedReviewEvent());
  }

  @Test
  void refusedDismissalIsLoggedWithThePermissionHint() {
    when(reviewClient.dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong(), anyString()))
        .thenThrow(
            new WebApplicationException(
                Response.status(403)
                    .entity("{\"message\":\"Resource not accessible by integration\"}")
                    .build()));

    try (var log = CapturedLog.of(ApprovalWithdrawals.class)) {
      post(
          "sha3",
          heldOnCi(),
          List.of(
              review(1L, "APPROVED", "sha1", BOT_LOGIN),
              review(2L, "APPROVED", "sha2", BOT_LOGIN)));

      verify(reviewClient, times(1))
          .dismissReview(
              anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong(), anyString());
      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      assertTrue(warnings.getFirst().contains("Pull requests: write"), warnings.getFirst());
    }
  }

  @Test
  void dismissalMessageNamesTheHeadThatWasNotApproved() {
    assertEquals(
        "ThrillhouseBot withdrew this approval: its review round for sha2 did not approve the"
            + " pull request.",
        ApprovalWithdrawals.approvalWithdrawnMessage(BotIdentity.of(BOT_LOGIN), "sha2"));
  }

  /** A custom App withdraws its approvals under its own name, on a round and on a push. */
  @Test
  void aCustomLoginWithdrawsItsApprovalsUnderItsOwnName() {
    var acme = publisherFor(BotIdentity.of("acme-reviewer[bot]"));

    acme.postReview(
        ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
            .auth("auth")
            .commitSha("sha2")
            .result(heldOnCi())
            .lineResolver(new DiffLineResolver(Map.of()))
            .priorReviews(List.of(review(1L, "APPROVED", "sha1", "acme-reviewer[bot]")))
            .build());
    acme.withdrawApprovalsAfterPush(
        "auth", "o", "r", 1, "sha3", List.of(review(2L, "APPROVED", "sha2", "acme-reviewer[bot]")));

    var messages = ArgumentCaptor.forClass(String.class);
    verify(reviewClient, times(2))
        .dismissReview(
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyInt(),
            anyLong(),
            messages.capture());
    assertEquals(
        List.of(
            "Acme-reviewer withdrew this approval: its review round for sha2 did not approve the"
                + " pull request.",
            "Acme-reviewer withdrew this approval: commits were pushed after it, and sha3 has not"
                + " been reviewed yet."),
        messages.getAllValues());
  }

  @Test
  void pushDismissalMessageSaysTheNewHeadHasNoReviewYet() {
    assertEquals(
        "ThrillhouseBot withdrew this approval: commits were pushed after it, and sha2 has not"
            + " been reviewed yet.",
        ApprovalWithdrawals.approvalWithdrawnOnPushMessage(BotIdentity.of(BOT_LOGIN), "sha2"));
  }

  private void verifyDismissedOnPush(long reviewId, String headSha) {
    verify(reviewClient)
        .dismissReview(
            "auth",
            "application/vnd.github+json",
            "o",
            "r",
            1,
            reviewId,
            ApprovalWithdrawals.approvalWithdrawnOnPushMessage(BotIdentity.of(BOT_LOGIN), headSha));
  }

  @Test
  void pushWithdrawsEveryStandingBotApprovalNewestFirstAndPostsNothing() {
    try (var log = CapturedLog.of(ApprovalWithdrawals.class)) {
      publisher.withdrawApprovalsAfterPush(
          "auth",
          "o",
          "r",
          1,
          "sha3",
          List.of(
              review(1L, "APPROVED", "sha1", BOT_LOGIN),
              review(2L, "APPROVED", "sha2", BOT_LOGIN),
              review(3L, "APPROVED", "sha2", "maintainer"),
              review(4L, "DISMISSED", "sha1", BOT_LOGIN)));

      var order = org.mockito.Mockito.inOrder(reviewClient);
      order
          .verify(reviewClient)
          .dismissReview(
              anyString(), anyString(), anyString(), anyString(), anyInt(), eq(2L), anyString());
      order
          .verify(reviewClient)
          .dismissReview(
              anyString(), anyString(), anyString(), anyString(), anyInt(), eq(1L), anyString());
      verifyDismissedOnPush(2L, "sha3");
      verifyDismissedOnPush(1L, "sha3");
      org.mockito.Mockito.verifyNoMoreInteractions(reviewClient);
      assertEquals(2, log.at(Level.INFO).size(), log.at(Level.INFO).toString());
      assertTrue(
          log.at(Level.INFO).stream()
              .allMatch(
                  line ->
                      line.endsWith("commits were pushed after it and sha3 has not been reviewed")),
          log.at(Level.INFO).toString());
    }
  }

  @Test
  void pushDismissalRefusedForWantOfPermissionIsLoggedAndStopsTheWalk() {
    when(reviewClient.dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong(), anyString()))
        .thenThrow(
            new WebApplicationException(
                Response.status(403)
                    .entity("{\"message\":\"Resource not accessible by integration\"}")
                    .build()));

    try (var log = CapturedLog.of(ApprovalWithdrawals.class)) {
      publisher.withdrawApprovalsAfterPush(
          "auth",
          "o",
          "r",
          1,
          "sha3",
          List.of(
              review(1L, "APPROVED", "sha1", BOT_LOGIN),
              review(2L, "APPROVED", "sha2", BOT_LOGIN)));

      verify(reviewClient, times(1))
          .dismissReview(
              anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong(), anyString());
      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      assertTrue(warnings.getFirst().contains("Pull requests: write"), warnings.getFirst());
      assertTrue(
          warnings
              .getFirst()
              .contains("although commits were pushed after it and sha3 has not been reviewed"),
          warnings.getFirst());
      assertFalse(warnings.getFirst().contains("round"), warnings.getFirst());
    }
  }

  @Test
  void pushDismissalThatFailsOtherwiseStillTriesTheOlderApprovals() {
    when(reviewClient.dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), eq(2L), anyString()))
        .thenThrow(new WebApplicationException(502));

    publisher.withdrawApprovalsAfterPush(
        "auth",
        "o",
        "r",
        1,
        "sha3",
        List.of(
            review(1L, "APPROVED", "sha1", BOT_LOGIN), review(2L, "APPROVED", "sha2", BOT_LOGIN)));

    verifyDismissedOnPush(1L, "sha3");
  }

  @Test
  void roundThatDoesNotApproveSkipsAnApprovalThePushAlreadyDismissed() {
    // The push dismissed the approval of sha1; the listing the later round reads says so.
    post("sha2", heldOnCi(), List.of(review(1L, "DISMISSED", "sha1", BOT_LOGIN)));

    verifyNothingDismissed();
    assertEquals("COMMENT", postedReviewEvent());
  }

  @Test
  void roundLogsItsOwnReasonForADismissal() {
    try (var log = CapturedLog.of(ApprovalWithdrawals.class)) {
      post("sha2", heldOnCi(), List.of(review(1L, "APPROVED", "sha1", BOT_LOGIN)));

      assertTrue(
          log.at(Level.INFO)
              .contains("Dismissed approval 1 on o/r #1 — the round for sha2 did not approve"),
          log.at(Level.INFO).toString());
    }
  }

  @Test
  void reviewBodyNamingClosuresIsNotReadBackAsAPreviousFinding() {
    // The section names findings the round just closed, so a later round that falls back to the
    // last bot review body for its previous-findings context must not hand them to the model as
    // issues "flagged in the previous review" and re-open every one of them (#455).
    var body =
        ClosedFindingNames.reviewBodySection(
            RESOLVED_FOLLOW_UP, List.of(THREADLESS_PREVIOUS), BotIdentity.of(BOT_LOGIN));

    assertTrue(FollowUpAnalyzer.isSelfAuthoredStatusBody(body), body);
  }

  /** A follow-up that raised nothing and is held because no stored earlier round could be read. */
  private static ReviewResult heldOnUnreadableRounds() {
    return ReviewResult.builder(
            List.of(),
            new ReviewResult.Verdict(
                ReviewState.COMMENT, true, ReviewResult.CheckRunSettings.DEFAULT))
        .summaryMarkdown("summary")
        .build();
  }

  /** A failed check is said to have failed, and a pending one to be pending. */
  @Test
  void theReviewBodySaysACheckFailedOrIsPending() {
    var held =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .offendingCiChecks(
                List.of(
                    new ReviewResult.CiCheck("test", "check-run", "failing", "failure"),
                    new ReviewResult.CiCheck("lint", "check-run", "pending", null)))
            .build();

    post("sha2", held, List.of());

    var posted = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewClient)
        .createReview(anyString(), anyString(), eq("o"), eq("r"), eq(1), posted.capture());
    var body = posted.getValue().body();
    assertTrue(body.contains("\n- Check `test` failed\n"), body);
    assertTrue(body.contains("\n- Check `lint` is pending"), body);
    assertFalse(body.contains("is failed"), body);
    assertTrue(FollowUpAnalyzer.isSelfAuthoredStatusBody(body), body);
  }

  @Test
  void aRoundHeldOnUnreadableEarlierRoundsSaysSoInTheReviewBody() {
    post("sha2", heldOnUnreadableRounds(), List.of());

    var posted = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewClient)
        .createReview(anyString(), anyString(), eq("o"), eq("r"), eq(1), posted.capture());
    assertEquals("COMMENT", posted.getValue().event());
    var body = posted.getValue().body();
    assertEquals(
        ReadBackMarkers.markedAsStatus(ReviewResult.PRIOR_ROUNDS_UNREADABLE_NOTICE.strip()), body);
    // The bot's own sentence about its verdict is never offered back to the model as a finding.
    assertTrue(FollowUpAnalyzer.isSelfAuthoredStatusBody(body), body);
  }

  @Test
  void unanchoredListIsFlatWhenNestedDetailsAreOffAndNestedWhenOn() {
    var finding =
        new Finding(
            RiskLevel.HIGH,
            Confidence.MEDIUM,
            "src/Service.java",
            18,
            "Unchecked return",
            "Check return value before dereferencing.",
            null,
            null);
    var result =
        ReviewResult.builder(List.of(finding), ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .highCount(1)
            .highestRisk(RiskLevel.HIGH)
            .firstReview(true)
            .summaryMarkdown("summary")
            .build();
    when(reviewConfig.batchedInlineReviewEnabled()).thenReturn(false);
    when(reviewConfig.maxReviewComments()).thenReturn(10);
    when(reviewConfig.blockingStrictness()).thenReturn("balanced");
    when(reviewClient.createReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), any()))
        .thenReturn(
            GitHubReviewClient.ReviewResponse.builder(10L)
                .body("")
                .state("CHANGES_REQUESTED")
                .commitId("sha1")
                .user(new GitHubReviewClient.ReviewResponse.User(BOT_LOGIN))
                .build());

    post("sha1", result, List.of());
    var unsetPosted = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewClient)
        .createReview(anyString(), anyString(), eq("o"), eq("r"), eq(1), unsetPosted.capture());
    String unsetBody = unsetPosted.getValue().body();
    assertTrue(
        unsetBody.contains(
            "- **HIGH:** Unchecked return (`src/Service.java:18`) _(medium confidence — verify before acting)_"),
        unsetBody);
    assertFalse(unsetBody.contains("<summary><strong>HIGH:"), unsetBody);

    var collapse = mock(ThrillhouseConfig.SummaryCollapseConfig.class);
    when(reviewConfig.summaryCollapse()).thenReturn(collapse);
    when(collapse.nestedFindingDetailsEnabled()).thenReturn(false);

    post("sha1", result, List.of());
    var disabledPosted = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewClient, times(2))
        .createReview(anyString(), anyString(), eq("o"), eq("r"), eq(1), disabledPosted.capture());
    assertFalse(disabledPosted.getValue().body().contains("<summary><strong>HIGH:"));

    when(collapse.nestedFindingDetailsEnabled()).thenReturn(true);

    post("sha1", result, List.of());
    var nestedPosted = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewClient, times(3))
        .createReview(anyString(), anyString(), eq("o"), eq("r"), eq(1), nestedPosted.capture());
    String nestedBody = nestedPosted.getValue().body();
    assertTrue(
        nestedBody.contains(
            "<details>\n<summary><strong>HIGH:</strong> Unchecked return</summary>\n\n`src/Service.java:18`\n\n"),
        nestedBody);
    assertTrue(nestedBody.contains("Check return value before dereferencing."), nestedBody);
    assertTrue(nestedBody.contains("_(medium confidence — verify before acting)_"), nestedBody);
    assertTrue(nestedBody.contains("\n</details>"), nestedBody);
  }

  @Test
  void everySkippedListIsSizedAgainstTheBodyAlreadyAssembled() {
    var collapse = mock(ThrillhouseConfig.SummaryCollapseConfig.class);
    when(reviewConfig.summaryCollapse()).thenReturn(collapse);
    when(collapse.nestedFindingDetailsEnabled()).thenReturn(true);

    var inline =
        new InlineFindingThreads.InlineCommentResult(
            List.of(),
            longFindings("Unanchored", 40),
            longFindings("Cap skipped", 40),
            List.of(),
            0,
            Map.of(),
            0,
            List.of());
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .summaryMarkdown("summary")
            .build();
    var post =
        ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
            .auth("auth")
            .commitSha("sha")
            .result(result)
            .lineResolver(new DiffLineResolver(Map.of()))
            .build();

    var used = 30_000;
    var body = String.join("\n\n", publisher.skippedFindingsBodyParts(inline, result, post, used));

    assertTrue(
        body.length() <= CommentBodyLimit.MAX_LENGTH - NestedFindingDetails.TRAILING_RESERVE - used,
        "body length: " + body.length());
    assertEquals(occurrences(body, "<details>"), occurrences(body, "</details>"));
    assertTrue(body.contains("omitted to fit GitHub's comment size limit"), body);
  }

  private static List<Finding> longFindings(String prefix, int count) {
    var findings = new ArrayList<Finding>();
    for (var i = 0; i < count; i++) {
      findings.add(
          new Finding(
              RiskLevel.HIGH,
              Confidence.MEDIUM,
              "src/Service.java",
              18 + i,
              prefix + " " + i,
              "x".repeat(1_500),
              null,
              null));
    }
    return findings;
  }

  private static long occurrences(String text, String needle) {
    return Pattern.compile(Pattern.quote(needle)).matcher(text).results().count();
  }

  /** A hold that only a push ends says so, and sends no one to a thread that is not there. */
  @Test
  void aRoundHeldUntilAPushSaysSoInTheReviewBody() {
    var held =
        ReviewResult.builder(
                List.of(),
                new ReviewResult.Verdict(null, true, ReviewResult.CheckRunSettings.DEFAULT, true))
            .summaryMarkdown("summary")
            .build();

    post("sha2", held.toBuilder().verdict(commented(held)).build(), List.of());

    var posted = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewClient)
        .createReview(anyString(), anyString(), eq("o"), eq("r"), eq(1), posted.capture());
    var body = posted.getValue().body();
    assertTrue(body.contains("until a new commit is pushed"), body);
    assertFalse(body.contains("for this round"), body);
    assertFalse(body.contains("thread"), body);
    assertTrue(FollowUpAnalyzer.isSelfAuthoredStatusBody(body), body);
  }

  /** {@code round}'s verdict as a comment; the one worked out from its risk keeps the hold. */
  private static ReviewResult.Verdict commented(ReviewResult round) {
    var verdict = round.verdict();
    assertTrue(verdict.heldUntilPush());
    return new ReviewResult.Verdict(
        ReviewState.COMMENT, true, verdict.checkRunSettings(), verdict.heldUntilPush());
  }
}
