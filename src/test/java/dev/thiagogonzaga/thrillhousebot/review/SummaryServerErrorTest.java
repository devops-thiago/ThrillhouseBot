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

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * #1799: on #1719 GitHub answered the conversation read of a round with a 503 once, the summary
 * write was dropped, and the pull request merged with a summary of the head before. The reads are
 * the real default methods of the comment client, so a single attempt is what GitHub sees.
 */
class SummaryServerErrorTest {

  private static final String OLD_HEAD = "93a011e0000000000000000000000000000000aa";
  private static final String NEW_HEAD = "07f4674000000000000000000000000000000bb";

  private static final GitHubReviewClient.ReviewResponse.User BOT =
      new GitHubReviewClient.ReviewResponse.User("thrillhousebot");

  private final GitHubCommentClient commentClient = mock(GitHubCommentClient.class);
  private final GitHubReviewClient reviewClient = mock(GitHubReviewClient.class);
  private final ThrillhouseConfig config = mock(ThrillhouseConfig.class);
  private final ThrillhouseConfig.ReviewConfig reviewConfig =
      mock(ThrillhouseConfig.ReviewConfig.class);
  private final ThrillhouseConfig.GitHubConfig githubConfig =
      mock(ThrillhouseConfig.GitHubConfig.class);
  private final ThrillhouseConfig.AgentNextStepsConfig agentNextStepsConfig =
      mock(ThrillhouseConfig.AgentNextStepsConfig.class);

  private final ReviewPublisher publisher =
      new ReviewPublisher(
          reviewClient,
          commentClient,
          mock(ReviewThreadService.class),
          mock(SuggestionFormatter.class),
          mock(FollowUpAnalyzer.class),
          mock(PrLabeler.class),
          config,
          BotIdentity.of("thrillhousebot"),
          new PendingReviewGuard(),
          new StrandedThreads(
              reviewClient, BotIdentity.of("thrillhousebot"), new WithdrawalTiming()));

  @BeforeEach
  void stubConfig() {
    when(config.review()).thenReturn(reviewConfig);
    when(config.github()).thenReturn(githubConfig);
    when(githubConfig.writeRetryBudget()).thenReturn(Duration.ofMinutes(5));
    when(reviewConfig.agentNextSteps()).thenReturn(agentNextStepsConfig);
    when(agentNextStepsConfig.enabled()).thenReturn(false);
    doCallRealMethod()
        .when(commentClient)
        .listComments(anyString(), anyString(), anyString(), anyString(), anyInt());
    doCallRealMethod()
        .when(commentClient)
        .listCommentsPage(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt(), anyInt());
  }

  /** A 503 the way the edge sends it: no body. {@code Retry-After: 0} keeps the wait instant. */
  private static WebApplicationException unavailable() {
    return new WebApplicationException(Response.status(503).header("Retry-After", "0").build());
  }

  private static ReviewPublisher.SummaryRequest followUpOn(String head) {
    var round =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .summaryMarkdown("summary of " + head)
            .previousStatuses(
                List.of(new ReviewResult.PreviousFindingStatus(1, "resolved", "fixed")))
            .build();
    return new ReviewPublisher.SummaryRequest(
        "auth",
        "o",
        "r",
        1,
        round,
        false,
        null,
        new DiffLineResolver(Map.of(), Set.of()),
        head,
        List.of(),
        InlineComments.NONE);
  }

  @Test
  void aConversationReadGitHubAnswersWith503OnceStillEditsTheSummaryForTheNewHead() {
    var previous =
        IssueComments.of(
            5L,
            PrSummaryGenerator.SUMMARY_MARKER
                + "\n<!-- thrillhousebot:findings v=1 head="
                + OLD_HEAD
                + " [] -->\nsummary of "
                + OLD_HEAD,
            BOT);
    when(commentClient.listCommentsPageOnce(
            anyString(), anyString(), eq("o"), eq("r"), eq(1), anyInt(), eq(1)))
        .thenThrow(unavailable())
        .thenReturn(List.of(previous));

    publisher.publishSummary(followUpOn(NEW_HEAD));

    var edited = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .updateComment(anyString(), anyString(), eq("o"), eq("r"), eq(5L), edited.capture());
    assertTrue(edited.getValue().body().contains("head=" + NEW_HEAD));
    verify(commentClient, never())
        .createComment(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
  }
}
