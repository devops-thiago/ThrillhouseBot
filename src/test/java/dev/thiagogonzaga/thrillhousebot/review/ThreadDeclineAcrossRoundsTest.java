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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettingsResolver;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReplyAssistant;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.review.ai.TestResponseCaps;
import dev.thiagogonzaga.thrillhousebot.webhook.ManualReviewAuthorizer;
import dev.thiagogonzaga.thrillhousebot.webhook.TriggerDetector;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/**
 * #1710: what the bot answers to a {@code declined} replied on a finding's thread, held against
 * what the next review then does with that reply. The reply service and the rounds read the same
 * threads and the same stored rows.
 */
class ThreadDeclineAcrossRoundsTest {

  private static final ReviewResponse.Finding FINDING =
      FollowUpRounds.finding(
          "high",
          "high",
          "src/Sync.java",
          10,
          "Race condition on the cache",
          "Two requests can write the cache at once.");

  private static final ReviewResponse.Finding OTHER =
      FollowUpRounds.finding(
          "high", "high", "src/Page.java", 9, "Missing null check", "The page can be null.");

  private static final String DECLINE = "@thrillhousebot declined\n\n";

  /** A premise no review takes on a lone reply's word, so the backstop holds the finding. */
  private static final String HELD_REASON = "This cannot run concurrently.";

  private final FollowUpRounds pr = new FollowUpRounds(BlockingStrictness.BALANCED);

  /** The bot's answer to a maintainer's {@code reply}, already on {@code thread}. */
  private String answerOn(long thread, String reply) {
    var authorizer = mock(ManualReviewAuthorizer.class);
    when(authorizer.isAuthorized(any(), any(), anyLong(), any(), any())).thenReturn(true);
    when(authorizer.holdsWriteAccess(any(), any(), anyLong(), any(), any())).thenReturn(true);
    var reviews = mock(GitHubReviewClient.class);
    when(reviews.listPullRequestComments(any(), any(), any(), any(), anyInt()))
        .thenReturn(pr.context(List.of()).inlineComments());
    var assistant = mock(ReplyAssistant.class);
    var config = mock(ThrillhouseConfig.class, RETURNS_DEEP_STUBS);
    var service =
        new MaintainerReplyService(
            mock(GitHubAuthClient.class),
            authorizer,
            new TriggerDetector(),
            reviews,
            mock(GitHubCommentClient.class),
            mock(GitHubPullRequestClient.class),
            mock(ReviewDiffFormatter.class),
            assistant,
            mock(RepoSettingsResolver.class),
            FollowUpRounds.BOT,
            TestResponseCaps.defaults(),
            mock(ReviewThreadService.class),
            config,
            new ReviewTokenLedger(config),
            new PendingReviewGuard(Duration.ofSeconds(5)),
            pr.states);
    service.handle(
        new MaintainerReplyService.ReplyTask(
            "owner",
            "repo",
            1,
            1L,
            TestScopes.REPOSITORY_ID,
            "maintainer",
            "OWNER",
            reply,
            "t",
            "",
            true,
            thread,
            9999L,
            true,
            ""));
    verifyNoInteractions(assistant);
    var answer = ArgumentCaptor.forClass(GitHubReviewClient.ReplyToReviewCommentRequest.class);
    verify(reviews)
        .replyToReviewComment(any(), any(), any(), any(), eq(1), eq(thread), answer.capture());
    return answer.getValue().body();
  }

  /** The finding is raised, and with {@code older} a later round raises another one after it. */
  private void raised(boolean older) {
    pr.diff = "### src/Sync.java\n@@ -9,1 +9,2 @@\n context\n+cache.put(key, value);\n";
    pr.round(List.of(FINDING));
    if (older) {
      pr.round(List.of(OTHER));
    }
  }

  private void modelReports(String status) {
    pr.answer =
        statuses ->
            statuses.stream()
                .map(
                    s ->
                        new ReviewResponse.PreviousFindingStatus(
                            s.id(), status, "as reported", s.key()))
                .toList();
  }

  private List<String> openTitles() {
    return pr.open().stream().map(Finding::title).toList();
  }

  /** "Does not settle the finding by itself", and "still counts it" for one the review keeps. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingTheNextReviewKeepsOpenIsStillCounted(boolean older) {
    raised(older);
    pr.reply(FINDING, DECLINE + HELD_REASON);

    var answer = answerOn(pr.threadsOf(FINDING).getLast(), DECLINE + HELD_REASON);

    assertTrue(answer.contains("does not settle the finding by itself"), answer);
    assertTrue(pr.states.openKeys().contains(FollowUpRounds.key(FINDING)));
    assertTrue(
        answer.contains("If it keeps the finding open, the summary still counts it."), answer);
    var next = pr.round(List.of());
    assertEquals(older ? 2 : 1, next.unresolvedPreviousCount());
    assertTrue(openTitles().contains(FINDING.title()), next.previousStatuses().toString());
  }

  /**
   * A decline that stands takes the finding off the list, and the review that records it counts it
   * once, on an older round's finding too (#1410). The answer promises no word of it.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingWhoseDeclineStandsLeavesTheListAndTheAnswerPromisesNoMore(boolean older) {
    raised(older);
    pr.reply(FINDING, DECLINE + "Accepted for this release.");

    var answer = answerOn(pr.threadsOf(FINDING).getLast(), DECLINE + "Accepted for this release.");

    assertFalse(answer.contains("says whether"), answer);
    if (!older) {
      modelReports("justified");
    }
    var next = pr.round(List.of());
    assertFalse(openTitles().contains(FINDING.title()), next.previousStatuses().toString());
    assertEquals(1, next.previousCount("justified"), next.previousStatuses().toString());
    assertEquals(1, next.justifiedPreviousCount());
    var delta =
        FollowUpDeltaSummary.render(next, pr.lastPrevious, Finding::postsInline).orElseThrow();
    assertTrue(
        delta.contains(
            """
            - **Previous findings justified:** 1
              - `src/Sync.java:10` — Race condition on the cache
            """),
        delta);
    assertEquals(0, pr.round(List.of()).justifiedPreviousCount());
  }

  /** The conversation form the answer shows is applied to the finding's status. */
  @Test
  void theFormTheAnswerShowsIsAppliedByTheNextReview() {
    raised(false);
    pr.reply(FINDING, DECLINE + HELD_REASON);
    var answer = answerOn(pr.threadsOf(FINDING).getLast(), DECLINE + HELD_REASON);
    var form = "@thrillhousebot declined <path>:<line> — <title>";
    assertTrue(answer.contains("`" + form + "`, with the reason on the next line"), answer);

    pr.say(
        form.replace("<path>", FINDING.file())
                .replace("<line>", String.valueOf(FINDING.line()))
                .replace("<title>", FINDING.title())
            + "\nAccepted for this release.");
    var next = pr.round(List.of());

    assertEquals("justified", next.previousStatuses().get(0).status());
    assertEquals(
        FollowUpAnalyzer.conversationDeclinedNote(FollowUpRounds.BOT),
        next.previousStatuses().get(0).note());
    assertTrue(openTitles().isEmpty());
  }

  /**
   * A decline recorded while the model said nothing of the finding is in its row alone, so the next
   * round lists the finding to the model again: no new decline to count (#1410).
   */
  @Test
  void aDeclineAlreadyRecordedIsNotCountedAgainWhenTheModelReportsItsFinding() {
    raised(false);
    pr.say(
        "@thrillhousebot declined src/Sync.java:10 — "
            + FINDING.title()
            + "\nAccepted for this release.");
    pr.modelReports = false;
    assertEquals(1, pr.round(List.of()).justifiedPreviousCount());

    pr.modelReports = true;
    var next = pr.round(List.of());

    assertEquals(0, next.justifiedPreviousCount(), next.previousStatuses().toString());
    assertEquals(0, next.unresolvedPreviousCount(), next.previousStatuses().toString());
    assertTrue(openTitles().isEmpty());
  }

  /**
   * Two rows can answer to one finding's key, once a title is cut to its column. While one of them
   * is open, the decline of that finding is still to be counted (#1410).
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aDeclineIsCountedWhileARowOfItsFindingIsOpen(boolean open) {
    raised(false);
    pr.say(
        "@thrillhousebot declined src/Sync.java:10 — "
            + FINDING.title()
            + "\nAccepted for this release.");
    var key = Set.of(FollowUpRounds.key(FINDING));
    var ctx =
        pr.context(List.of()).toBuilder()
            .openBefore(open ? key : Set.of())
            .declinedBefore(key)
            .build();

    var result = pr.build(ctx, pr.guarded(ctx, List.of()));

    assertEquals(open ? 1 : 0, result.justifiedPreviousCount(), result.toString());
    assertEquals(0, result.unresolvedPreviousCount(), result.toString());
  }

  /** "Unless the reviewed code contradicts that reason": the diff has the concurrent call. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theFormTheAnswerShowsIsNotAppliedWhenTheCodeContradictsItsReason(boolean older) {
    raised(older);
    pr.diff =
        """
        ### src/Sync.java
        @@ -9,1 +9,3 @@
         context
        +executor.submit(() -> refresh(key));
        +cache.put(key, value);
        """;

    pr.say(
        "@thrillhousebot declined "
            + FINDING.file()
            + ":"
            + FINDING.line()
            + " — "
            + FINDING.title()
            + "\n"
            + HELD_REASON);
    pr.round(List.of());

    assertTrue(openTitles().contains(FINDING.title()));
  }

  /**
   * A reply on the thread the finding left behind says nothing of the open finding, and still keeps
   * a repeat out once that one is closed too. So the answer does not call the reply ignored.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aDeclineOnTheOlderThreadStillKeepsARepeatOutOnceTheNewerOneIsClosed(boolean declined) {
    pr.round(List.of(FINDING));
    modelReports("resolved");
    for (var raised :
        List.of(
            List.<ReviewResponse.Finding>of(),
            List.of(FINDING),
            List.<ReviewResponse.Finding>of())) {
      pr.push(FINDING.file());
      pr.round(raised);
    }
    if (declined) {
      var reply = DECLINE + "Accepted for this release.";
      pr.reply(FINDING, reply);
      assertEquals(
          MaintainerReplyService.THREAD_DECLINE_RAISED_AGAIN_ACK,
          answerOn(pr.threadsOf(FINDING).getFirst(), reply));
    }
    pr.push(FINDING.file());

    assertEquals(declined ? 0 : 1, pr.round(List.of(FINDING)).findings().size());
  }

  /** The finding closed and was raised again: its status follows the newer thread. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aDeclineOnTheThreadTheFindingLeftBehindIsSentToTheNewerOne(boolean onTheOlder) {
    pr.round(List.of(FINDING));
    pr.push(FINDING.file());
    modelReports("resolved");
    pr.round(List.of());
    pr.push(FINDING.file());
    pr.round(List.of(FINDING));
    var threads = pr.threadsOf(FINDING);
    assertEquals(2, threads.size());
    var reply = DECLINE + "Accepted for this release.";
    if (onTheOlder) {
      pr.reply(FINDING, reply);
    } else {
      pr.replyOnNewest(FINDING, reply);
    }

    var answer = answerOn(onTheOlder ? threads.getFirst() : threads.getLast(), reply);

    var sentOn =
        "This finding was raised again on a newer thread, and its status follows the replies"
            + " there. Post this reply on that thread instead.";
    assertEquals(onTheOlder, sentOn.equals(answer), answer);
    // The model reads either reply as a decline.
    modelReports("justified");
    var next = pr.round(List.of());
    assertEquals(
        onTheOlder ? "unresolved" : "justified",
        next.previousStatuses().get(0).status(),
        next.previousStatuses().toString());
  }
}
