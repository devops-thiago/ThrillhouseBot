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

import static dev.thiagogonzaga.thrillhousebot.review.ai.AiResults.aiOk;
import static dev.thiagogonzaga.thrillhousebot.review.ai.AiResults.aiReasonedAway;
import static dev.thiagogonzaga.thrillhousebot.review.ai.AiResults.aiTruncated;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLException;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettings;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettingsResolver;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReplyAssistant;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.review.ai.TestResponseCaps;
import dev.thiagogonzaga.thrillhousebot.webhook.ManualReviewAuthorizer;
import dev.thiagogonzaga.thrillhousebot.webhook.TriggerDetector;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.MockitoAnnotations;
import tools.jackson.databind.node.JsonNodeFactory;

class MaintainerReplyServiceTest {

  private static final String BOT = "thrillhousebot[bot]";
  private static final String AUTH = "token gh-abc";

  @Mock private GitHubAuthClient authClient;
  @Mock private ManualReviewAuthorizer authorizer;
  @Mock private GitHubReviewClient reviewClient;
  @Mock private GitHubCommentClient commentClient;
  @Mock private GitHubPullRequestClient prClient;
  @Mock private ReviewDiffFormatter diffFormatter;
  @Mock private ReplyAssistant replyAssistant;
  @Mock private RepoSettingsResolver repoSettingsResolver;
  @Mock private ReviewThreadService reviewThreadService;
  @Mock private FindingStates findingStates;
  @Mock private ThrillhouseConfig config;
  @Mock private ThrillhouseConfig.ReviewConfig reviewConfig;
  @Mock private ThrillhouseConfig.AiPricingConfig aiConfig;
  @Mock private ThrillhouseConfig.AiPricingConfig.ReasoningConfig reasoning;

  // A real TriggerDetector — its bot-login check is the actual logic we want exercised.
  private final TriggerDetector triggerDetector = new TriggerDetector();

  private MaintainerReplyService service;
  private ReviewTokenLedger tokenLedger;
  private final PendingReviewGuard pendingReviewGuard =
      new PendingReviewGuard(Duration.ofSeconds(5));

  @BeforeEach
  void setUp() {
    MockitoAnnotations.openMocks(this);
    when(config.review()).thenReturn(reviewConfig);
    when(config.ai()).thenReturn(aiConfig);
    when(aiConfig.reasoning()).thenReturn(reasoning);
    when(reasoning.effort()).thenReturn("low");
    tokenLedger = new ReviewTokenLedger(config);
    when(diffFormatter.withheld(any())).thenReturn(WithheldFiles.Globs.NONE);
    service = serviceWith(diffFormatter);
    when(authClient.getAuthHeader(anyLong(), anyString())).thenReturn(AUTH);
  }

  /**
   * Builds a service with the given diff formatter. The default suite uses the {@code @Mock} one
   * for interaction assertions; the per-repo-ignore and disclosure tests pass a <em>real</em>
   * {@link ReviewDiffFormatter} so the actual filtering and line-cap logic is exercised, not merely
   * a stubbed call.
   */
  private MaintainerReplyService serviceWith(ReviewDiffFormatter formatter) {
    return serviceWith(formatter, BotIdentity.from(null));
  }

  /** Builds a service with a non-default bot identity, for custom-login installs. */
  private MaintainerReplyService serviceWith(ReviewDiffFormatter formatter, BotIdentity identity) {
    return serviceWith(formatter, identity, findingStates);
  }

  private MaintainerReplyService serviceWith(
      ReviewDiffFormatter formatter, BotIdentity identity, FindingStates states) {
    return new MaintainerReplyService(
        authClient,
        authorizer,
        triggerDetector,
        reviewClient,
        commentClient,
        prClient,
        formatter,
        replyAssistant,
        repoSettingsResolver,
        identity,
        TestResponseCaps.defaults(),
        reviewThreadService,
        config,
        tokenLedger,
        pendingReviewGuard,
        states);
  }

  private static GitHubPullRequestClient.FileDiff fileDiff(
      String filename, String patch, int additions) {
    return GitHubPullRequestClient.FileDiff.builder(filename)
        .status("modified")
        .additions(additions)
        .changes(additions)
        .patch(patch)
        .build();
  }

  private static GitHubReviewClient.PullRequestComment comment(
      long id, Long inReplyToId, String login, String body) {
    return GitHubReviewClient.PullRequestComment.builder(id)
        .inReplyToId(inReplyToId)
        .path("src/Foo.java")
        .body(body)
        .user(new GitHubReviewClient.ReviewResponse.User(login))
        .build();
  }

  /** A comment with no {@code user} object at all (e.g. a deleted account). */
  private static GitHubReviewClient.PullRequestComment commentNoUser(
      long id, Long inReplyToId, String body) {
    return GitHubReviewClient.PullRequestComment.builder(id)
        .inReplyToId(inReplyToId)
        .path("src/Foo.java")
        .body(body)
        .user(null)
        .build();
  }

  private MaintainerReplyService.ReplyTask reviewThreadTask(boolean mentioned) {
    return new MaintainerReplyService.ReplyTask(
        "owner",
        "repo",
        42,
        12345L,
        67890L,
        "octocat",
        "OWNER",
        "Why is this flagged?",
        "PR Title",
        "PR body",
        true,
        99L,
        1000L,
        mentioned,
        "@@ -1 +1 @@ context");
  }

  /** A reply on thread 99 that carries {@code question}, by an author of {@code association}. */
  private static MaintainerReplyService.ReplyTask threadReply(String question, String association) {
    return new MaintainerReplyService.ReplyTask(
        "owner",
        "repo",
        42,
        12345L,
        67890L,
        "octocat",
        association,
        question,
        "PR Title",
        "PR body",
        true,
        99L,
        1000L,
        true,
        "@@ -1 +1 @@ context");
  }

  /** Thread 99 is the bot's finding on {@code src/Foo.java}. */
  private void botFindingThread() {
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(
                GitHubReviewClient.PullRequestComment.builder(99L)
                    .path("src/Foo.java")
                    .body("**HIGH — possible NPE** on user lookup")
                    .user(new GitHubReviewClient.ReviewResponse.User(BOT))
                    .line(10)
                    .originalLine(10)
                    .build(),
                comment(1000L, 99L, "octocat", "@thrillhousebot resolved")));
  }

  /** The body of the one reply posted on thread 99. */
  private String threadAck() {
    var reply = ArgumentCaptor.forClass(GitHubReviewClient.ReplyToReviewCommentRequest.class);
    verify(reviewClient)
        .replyToReviewComment(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), eq(99L), reply.capture());
    return reply.getValue().body();
  }

  // #1066: an in-thread clear directive is applied, never answered with model prose.
  @Test
  void aClearDirectiveRepliedOnAFindingThreadResolvesItAndAcknowledgesDeterministically() {
    authorize();
    botFindingThread();
    when(reviewThreadService.threadsByRootComment(AUTH, "owner", "repo", 42))
        .thenReturn(Map.of(99L, new ReviewThreadService.ThreadRef("T99", false)));
    when(reviewThreadService.resolve(AUTH, "T99")).thenReturn(true);

    service.handle(
        threadReply("@thrillhousebot resolved src/Foo.java:10 — possible NPE", "MEMBER"));

    verify(reviewThreadService).resolve(AUTH, "T99");
    assertEquals(MaintainerReplyService.threadClearedAck(BotIdentity.from(null)), threadAck());
    verifyNoInteractions(replyAssistant, commentClient);
  }

  private static final String NPE_KEY =
      SuggestionFormatter.findingKey("src/Foo.java", 10, "possible NPE");

  /** Thread 99 is the bot's finding, posted with its marker. */
  private void markedFindingThread() {
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(
                GitHubReviewClient.PullRequestComment.builder(99L)
                    .path("src/Foo.java")
                    .body(
                        "**HIGH — possible NPE**"
                            + SuggestionFormatter.findingMarker(
                                1, "src/Foo.java", 10, "possible NPE"))
                    .user(new GitHubReviewClient.ReviewResponse.User(BOT))
                    .line(10)
                    .originalLine(10)
                    .build(),
                comment(1000L, 99L, "octocat", "@thrillhousebot resolved")));
  }

  /** #1437: the bot resolved the thread and left the finding's row open until a later review. */
  @Test
  void aClearDirectiveThatResolvesTheThreadClosesTheFindingsRowToo() {
    authorize();
    markedFindingThread();
    when(reviewThreadService.threadsByRootComment(AUTH, "owner", "repo", 42))
        .thenReturn(Map.of(99L, new ReviewThreadService.ThreadRef("T99", false)));
    when(reviewThreadService.resolve(AUTH, "T99")).thenReturn(true);
    var stored = openRowInMemory();

    service.handle(threadReply("@thrillhousebot resolved", "OWNER"));

    assertEquals(FindingLedger.RESOLVED, stored.statusOf(NPE_KEY));
    assertEquals(MaintainerReplyService.threadClearedAck(BotIdentity.from(null)), threadAck());
  }

  /**
   * The finding was raised again after this thread closed: it is open on its newer thread, which is
   * the one the next review reads a clear on, so a reply on the old one closes nothing.
   */
  @Test
  void aClearDirectiveOnAnOlderThreadOfTheFindingLeavesItsRowOpen() {
    authorize();
    var marker = SuggestionFormatter.findingMarker(1, "src/Foo.java", 10, "possible NPE");
    var older =
        GitHubReviewClient.PullRequestComment.builder(99L)
            .path("src/Foo.java")
            .body(marker)
            .user(new GitHubReviewClient.ReviewResponse.User(BOT))
            .line(10)
            .build();
    var newer =
        GitHubReviewClient.PullRequestComment.builder(150L)
            .path("src/Foo.java")
            .body(marker)
            .user(new GitHubReviewClient.ReviewResponse.User(BOT))
            .line(10)
            .build();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(older, newer, comment(1000L, 99L, "octocat", "@thrillhousebot resolved")));
    when(reviewThreadService.threadsByRootComment(AUTH, "owner", "repo", 42))
        .thenReturn(Map.of(99L, new ReviewThreadService.ThreadRef("T99", true)));
    var stored = openRowInMemory();

    service.handle(threadReply("@thrillhousebot resolved", "OWNER"));

    assertEquals(FindingLedger.OPEN, stored.statusOf(NPE_KEY));
  }

  /** The row stays open while the thread does. */
  @Test
  void aClearDirectiveWhoseThreadStaysOpenLeavesTheRowOpen() {
    authorize();
    markedFindingThread();
    when(reviewThreadService.threadsByRootComment(AUTH, "owner", "repo", 42))
        .thenReturn(Map.of(99L, new ReviewThreadService.ThreadRef("T99", false)));
    var stored = openRowInMemory();

    service.handle(threadReply("@thrillhousebot resolved", "OWNER"));

    assertEquals(FindingLedger.OPEN, stored.statusOf(NPE_KEY));
  }

  /** The next review reads the same reply, so a lost write costs nothing here. */
  @Test
  void aRowThatCannotBeClosedDoesNotCostTheAcknowledgement() {
    authorize();
    markedFindingThread();
    when(reviewThreadService.threadsByRootComment(AUTH, "owner", "repo", 42))
        .thenReturn(Map.of(99L, new ReviewThreadService.ThreadRef("T99", true)));
    openRowInMemory().losesWrites = true;

    service.handle(threadReply("@thrillhousebot resolved", "OWNER"));

    assertEquals(MaintainerReplyService.threadClearedAck(BotIdentity.from(null)), threadAck());
  }

  /** The service over rows kept in memory, holding thread 99's finding open. */
  private InMemoryFindingStates openRowInMemory() {
    var stored = new InMemoryFindingStates(BotIdentity.from(null));
    stored.rows.put(
        NPE_KEY,
        new FindingLedger.Row(
            NPE_KEY,
            new FindingLedger.Subject("src/Foo.java", 10, "high", "high", "possible NPE", null),
            null,
            null,
            new FindingLedger.Status(FindingLedger.OPEN, "h1", "h1", null),
            FindingLedger.Thread.NONE));
    service = serviceWith(diffFormatter, BotIdentity.from(null), stored);
    return stored;
  }

  @Test
  void aBareClearDirectiveOnAnAlreadyResolvedThreadIsAcknowledgedWithoutResolvingAgain() {
    authorize();
    botFindingThread();
    when(reviewThreadService.threadsByRootComment(AUTH, "owner", "repo", 42))
        .thenReturn(Map.of(99L, new ReviewThreadService.ThreadRef("T99", true)));

    service.handle(threadReply("@thrillhousebot resolved", "OWNER"));

    verify(reviewThreadService, never()).resolve(any(), any());
    assertEquals(MaintainerReplyService.threadClearedAck(BotIdentity.from(null)), threadAck());
    verifyNoInteractions(replyAssistant);
  }

  /** The acknowledgement never claims a close GitHub did not confirm. */
  @Test
  void aThreadThatCouldNotBeResolvedGetsTheAckThatClaimsNoClose() {
    authorize();
    botFindingThread();
    when(reviewThreadService.threadsByRootComment(AUTH, "owner", "repo", 42))
        .thenReturn(Map.of(99L, new ReviewThreadService.ThreadRef("T99", false)));
    when(reviewThreadService.resolve(AUTH, "T99")).thenReturn(false);

    service.handle(threadReply("@thrillhousebot resolved", "OWNER"));

    assertEquals(MaintainerReplyService.THREAD_CLEAR_PENDING_ACK, threadAck());
    verifyNoInteractions(replyAssistant);
  }

  // #1471: a missing App permission is permanent, so the ack names it instead of "just now".
  @Test
  void aRefusalForAMissingPermissionGetsTheAckThatNamesIt() {
    authorize();
    botFindingThread();
    when(reviewThreadService.threadsByRootComment(AUTH, "owner", "repo", 42))
        .thenReturn(Map.of(99L, new ReviewThreadService.ThreadRef("T99", false)));
    when(reviewThreadService.resolve(AUTH, "T99"))
        .thenThrow(refusal("Resource not accessible by integration"));

    service.handle(threadReply("@thrillhousebot resolved", "OWNER"));

    assertEquals(MaintainerReplyService.THREAD_CLEAR_NOT_PERMITTED_ACK, threadAck());
    assertTrue(threadAck().contains("`Contents: Read & write`"));
    verifyNoInteractions(replyAssistant);
  }

  @Test
  void anyOtherRefusalGetsTheAckThatClaimsNoClose() {
    authorize();
    botFindingThread();
    when(reviewThreadService.threadsByRootComment(AUTH, "owner", "repo", 42))
        .thenReturn(Map.of(99L, new ReviewThreadService.ThreadRef("T99", false)));
    when(reviewThreadService.resolve(AUTH, "T99"))
        .thenThrow(refusal("Could not resolve to a node"));

    service.handle(threadReply("@thrillhousebot resolved", "OWNER"));

    assertEquals(MaintainerReplyService.THREAD_CLEAR_PENDING_ACK, threadAck());
  }

  private static GitHubGraphQLException refusal(String message) {
    var errors = JsonNodeFactory.instance.arrayNode();
    errors.addObject().put("message", message);
    return GitHubGraphQLException.from(errors);
  }

  @Test
  void aThreadMissingFromTheListingGetsTheAckThatClaimsNoClose() {
    authorize();
    botFindingThread();
    when(reviewThreadService.threadsByRootComment(AUTH, "owner", "repo", 42)).thenReturn(Map.of());

    service.handle(threadReply("@thrillhousebot resolved", "OWNER"));

    assertEquals(MaintainerReplyService.THREAD_CLEAR_PENDING_ACK, threadAck());
  }

  @Test
  void aFailedThreadLookupGetsTheAckThatClaimsNoClose() {
    authorize();
    botFindingThread();
    when(reviewThreadService.threadsByRootComment(AUTH, "owner", "repo", 42))
        .thenThrow(new IllegalStateException("graphql down"));

    service.handle(threadReply("@thrillhousebot resolved", "OWNER"));

    assertEquals(MaintainerReplyService.THREAD_CLEAR_PENDING_ACK, threadAck());
    verifyNoInteractions(replyAssistant);
  }

  @Test
  void aClearDirectiveFromAnAuthorWithoutWriteAccessResolvesNothing() {
    authorize();
    botFindingThread();

    service.handle(threadReply("@thrillhousebot resolved", "CONTRIBUTOR"));

    verifyNoInteractions(reviewThreadService, replyAssistant);
    assertEquals(
        MaintainerReplyService.clearDirectiveUnauthorizedAck(BotIdentity.from(null)), threadAck());
  }

  /**
   * An organization member is not a maintainer of every repository: the association passes the
   * first check, and GitHub's permission answer (read) is what decides.
   */
  @Test
  void aClearDirectiveFromAMemberWithoutConfirmedWriteAccessResolvesNothing() {
    authorize();
    botFindingThread();
    when(authorizer.holdsWriteAccess("owner", "repo", 12345L, "octocat", "MEMBER"))
        .thenReturn(false);

    service.handle(threadReply("@thrillhousebot resolved", "MEMBER"));

    verifyNoInteractions(reviewThreadService, replyAssistant);
    assertEquals(
        MaintainerReplyService.clearDirectiveUnauthorizedAck(BotIdentity.from(null)), threadAck());
  }

  /** A directive naming another file is about another finding: lean to hold. */
  @Test
  void aClearDirectiveNamingAnotherFileResolvesNothingHere() {
    authorize();
    botFindingThread();

    service.handle(threadReply("@thrillhousebot resolved src/Bar.java:3 — other", "OWNER"));

    verifyNoInteractions(reviewThreadService, replyAssistant);
    assertEquals(
        MaintainerReplyService.threadClearOtherFindingAck(BotIdentity.from(null)), threadAck());
    assertTrue(threadAck().contains("reply `@thrillhousebot resolved` here"), threadAck());
  }

  /** The reply names the login the deployment answers to, not the default one. */
  @Test
  void theReplyToADirectiveNamingAnotherFindingNamesTheConfiguredLogin() {
    authorize();
    // The thread is recognised by the trigger detector, which this test leaves on its defaults,
    // and the reply is worded by the service, under the login it was given.
    botFindingThread();
    var custom = serviceWith(diffFormatter, BotIdentity.of("my-review-bot[bot]"));

    custom.handle(threadReply("@my-review-bot resolved src/Bar.java:3 — other", "OWNER"));

    assertTrue(threadAck().contains("reply `@my-review-bot resolved` here"), threadAck());
    assertFalse(threadAck().contains("thrillhousebot"), threadAck());
  }

  /** Another line of the same file is another finding too. */
  @Test
  void aClearDirectiveNamingAnotherLineOfTheSameFileResolvesNothingHere() {
    authorize();
    botFindingThread();

    service.handle(threadReply("@thrillhousebot resolved src/Foo.java:15 — other bug", "OWNER"));

    verifyNoInteractions(reviewThreadService, replyAssistant);
    assertEquals(
        MaintainerReplyService.threadClearOtherFindingAck(BotIdentity.from(null)), threadAck());
  }

  /** An outdated thread keeps its original line, which the locator may name. */
  @Test
  void aClearDirectiveNamingTheThreadsOriginalLineResolvesIt() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(
                GitHubReviewClient.PullRequestComment.builder(99L)
                    .path("src/Foo.java")
                    .body("**HIGH — possible NPE**")
                    .user(new GitHubReviewClient.ReviewResponse.User(BOT))
                    .line(null)
                    .originalLine(10)
                    .build()));
    when(reviewThreadService.threadsByRootComment(AUTH, "owner", "repo", 42))
        .thenReturn(Map.of(99L, new ReviewThreadService.ThreadRef("T99", false)));
    when(reviewThreadService.resolve(AUTH, "T99")).thenReturn(true);

    service.handle(threadReply("@thrillhousebot resolved src/Foo.java:10", "OWNER"));

    assertEquals(MaintainerReplyService.threadClearedAck(BotIdentity.from(null)), threadAck());
  }

  /**
   * #1360: a thread on removed lines is shown at base-side line 50, and its marker carries the
   * finding's own line 10, which the summary shows. A clear naming either resolves it.
   */
  @Test
  void aClearDirectiveOnAThreadOnRemovedLinesMayNameItsFindingsLine() {
    for (var naming : List.of("src/Foo.java:10", "src/Foo.java:50")) {
      Mockito.clearInvocations(reviewClient, reviewThreadService);
      authorize();
      when(reviewClient.listPullRequestComments(
              eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
          .thenReturn(
              List.of(
                  GitHubReviewClient.PullRequestComment.builder(99L)
                      .path("src/Foo.java")
                      .body(
                          "**HIGH — possible NPE**\n\n"
                              + SuggestionFormatter.withMarkedLine(
                                  SuggestionFormatter.findingMarker(1, "src/Foo.java", 10, "NPE"),
                                  10))
                      .user(new GitHubReviewClient.ReviewResponse.User(BOT))
                      .line(50)
                      .originalLine(50)
                      .build()));
      when(reviewThreadService.threadsByRootComment(AUTH, "owner", "repo", 42))
          .thenReturn(Map.of(99L, new ReviewThreadService.ThreadRef("T99", false)));
      when(reviewThreadService.resolve(AUTH, "T99")).thenReturn(true);

      service.handle(threadReply("@thrillhousebot resolved " + naming, "OWNER"));

      assertEquals(
          MaintainerReplyService.threadClearedAck(BotIdentity.from(null)), threadAck(), naming);
    }
  }

  @Test
  void aClearDirectiveOnAThreadThatIsNotTheBotsClosesNothing() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(comment(99L, null, "someone", "a human's review comment")));

    service.handle(threadReply("@thrillhousebot resolved", "OWNER"));

    verifyNoInteractions(reviewThreadService, replyAssistant);
    assertEquals(MaintainerReplyService.THREAD_CLEAR_NOT_A_FINDING_ACK, threadAck());
  }

  /** The bot's acknowledgement shows the directive as documentation, never as a new directive. */
  @Test
  void theThreadClearedAckIsNotItselfADirective() {
    var identity = BotIdentity.from(null);
    assertFalse(
        FollowUpAnalyzer.isClearDirective(
            MaintainerReplyService.threadClearedAck(identity), identity));
  }

  /** The decline a maintainer replied on a finding's thread on #1647. */
  private static final String DECLINE_ON_THREAD =
      """
      @thrillhousebot declined pom.xml:20 — PR description states a different release date and \
      output timestamp than the diff adds

      Nothing to change in the code: `pom.xml` line 20 and the CHANGELOG heading carry the \
      intended date, 2026-12-08. The stale date was in the PR description, which now says \
      2026-12-08 and gives the timestamp as `2026-12-08T16:09:40Z`.
      """;

  /** Thread 99 opens with {@code body}, posted by {@code login} on {@code pom.xml:20}. */
  private void threadOpenedWith(String login, String body) {
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(
                GitHubReviewClient.PullRequestComment.builder(99L)
                    .path("pom.xml")
                    .body(body)
                    .user(new GitHubReviewClient.ReviewResponse.User(login))
                    .line(20)
                    .originalLine(20)
                    .build()));
  }

  /** Thread 99 is the bot's finding, and the assistant has the answer it gave on #1647. */
  private void descriptionFindingThread() {
    threadOpenedWith(
        BOT,
        "**PR description states a different release date**\n\n"
            + SuggestionFormatter.findingMarker(1, "pom.xml", 20, "PR description"));
    assistantClaimsTheFindingResolved();
  }

  private void assistantClaimsTheFindingResolved() {
    when(replyAssistant.reply(any(), any(), any(), any(), any()))
        .thenReturn(aiOk("Agreed, so I'm marking this finding resolved."));
  }

  // #1710: a decline replied on a thread settles nothing by itself, and no model answers it.
  @Test
  void aDeclineDirectiveRepliedOnAFindingThreadGetsTheFixedAcknowledgement() {
    authorize();
    descriptionFindingThread();

    service.handle(threadReply(DECLINE_ON_THREAD, "OWNER"));

    assertEquals(
        "On a review thread, a decline does not settle the finding by itself. While the finding is"
            + " open, the next review weighs this reply as the maintainer's answer. If it keeps the"
            + " finding open, the summary still counts it. The next review applies a decline posted"
            + " on the pull request's conversation as `@thrillhousebot declined"
            + " <path>:<line> — <title>`, with the reason on the next line, unless the reviewed code"
            + " contradicts that reason.",
        threadAck());
    verifyNoInteractions(replyAssistant, reviewThreadService, commentClient, findingStates);
  }

  /** A decline is answered the same way whether or not it names a finding, this one or another. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "@thrillhousebot declined, it is by design",
        "@thrillhousebot declined src/Other.java:3 — another finding",
        "@thrillhousebot declined pom.xml:20 — one\n\n@thrillhousebot declined pom.xml:30 — two",
        "> @thrillhousebot resolved\n\n@thrillhousebot declined, it is by design"
      })
  void everyDeclineOnAFindingThreadGetsTheSameAcknowledgement(String decline) {
    authorize();
    descriptionFindingThread();

    service.handle(threadReply(decline, "OWNER"));

    assertEquals(MaintainerReplyService.threadDeclineAck(BotIdentity.from(null)), threadAck());
    verifyNoInteractions(replyAssistant, reviewThreadService);
  }

  @Test
  void theThreadDeclineAcknowledgementNamesTheConfiguredLogin() {
    authorize();
    descriptionFindingThread();
    var identity = BotIdentity.of("my-review-bot[bot]");

    serviceWith(diffFormatter, identity)
        .handle(threadReply("@my-review-bot declined, it is by design", "OWNER"));

    assertEquals(MaintainerReplyService.threadDeclineAck(identity), threadAck());
    assertTrue(threadAck().contains("`@my-review-bot declined <path>:<line>"), threadAck());
    assertFalse(threadAck().contains("thrillhousebot"), threadAck());
    verifyNoInteractions(replyAssistant);
  }

  /** A member whose write access GitHub does not confirm declines nothing. */
  @Test
  void aThreadDeclineWithoutConfirmedWriteAccessSaysNothingWillBeDeclined() {
    authorize();
    descriptionFindingThread();
    when(authorizer.holdsWriteAccess("owner", "repo", 12345L, "octocat", "MEMBER"))
        .thenReturn(false);

    service.handle(threadReply(DECLINE_ON_THREAD, "MEMBER"));

    assertEquals(
        MaintainerReplyService.declineDirectiveUnauthorizedAck(BotIdentity.from(null)),
        threadAck());
    verifyNoInteractions(replyAssistant, reviewThreadService);
  }

  /** A human's thread, and a suggestion the bot posted for {@code /improve}, hold no finding. */
  @ParameterizedTest
  @ValueSource(strings = {"someone", BOT})
  void aDeclineOnAThreadThatIsNotAFindingSaysThereIsNothingToDecline(String login) {
    authorize();
    threadOpenedWith(login, "Consider a constant here.");
    assistantClaimsTheFindingResolved();

    service.handle(threadReply(DECLINE_ON_THREAD, "OWNER"));

    assertEquals(MaintainerReplyService.THREAD_DECLINE_NOT_A_FINDING_ACK, threadAck());
    verifyNoInteractions(replyAssistant, reviewThreadService);
  }

  /** A thread whose root was not read is not said to hold no finding. */
  @Test
  void aDeclineOnAThreadThatCouldNotBeReadGetsTheAcknowledgementOfAFindingThread() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenThrow(new IllegalStateException("GitHub down"));
    assistantClaimsTheFindingResolved();

    service.handle(threadReply(DECLINE_ON_THREAD, "OWNER"));

    assertEquals(MaintainerReplyService.threadDeclineAck(BotIdentity.from(null)), threadAck());
    verifyNoInteractions(replyAssistant);
  }

  /** The review closes a finding for a reply that carries a clear, so the clear is answered. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "@thrillhousebot resolved\n\n@thrillhousebot declined, it is by design",
        "@thrillhousebot declined, it is by design\n\n@thrillhousebot resolved"
      })
  void aThreadReplyWithBothDirectivesIsAnsweredAsAClear(String both) {
    authorize();
    markedFindingThread();
    when(reviewThreadService.threadsByRootComment(AUTH, "owner", "repo", 42))
        .thenReturn(Map.of(99L, new ReviewThreadService.ThreadRef("T99", false)));
    when(reviewThreadService.resolve(AUTH, "T99")).thenReturn(true);

    service.handle(threadReply(both, "OWNER"));

    verify(reviewThreadService).resolve(AUTH, "T99");
    assertEquals(MaintainerReplyService.threadClearedAck(BotIdentity.from(null)), threadAck());
    verifyNoInteractions(replyAssistant);
  }

  /** Quoting the directive, or asking about it, is not using it: the assistant answers. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "@thrillhousebot what does this do?\n\n> @thrillhousebot declined pom.xml:20 — title",
        "@thrillhousebot what does this do?\n\n```\n@thrillhousebot declined pom.xml:20\n```",
        "@thrillhousebot what does `@thrillhousebot declined` do?",
        "@thrillhousebot declined?"
      })
  void aThreadReplyThatOnlyQuotesTheDeclineStillGetsAConversationalReply(String question) {
    authorize();
    descriptionFindingThread();
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("Answer."));

    service.handle(threadReply(question, "OWNER"));

    assertEquals("Answer.", threadAck());
  }

  /** The text beside the command makes no claim about the finding, and issues no directive. */
  @Test
  void theThreadDeclineAcknowledgementClaimsNoStatusAndIsNoDirective() {
    var identity = BotIdentity.from(null);
    var ack = MaintainerReplyService.threadDeclineAck(identity);
    var prose = ack.replaceAll("`[^`]*`", "");
    for (var claim : List.of("resolved", "closed", "declined", "marked")) {
      assertFalse(prose.contains(claim), prose);
    }
    assertFalse(FollowUpAnalyzer.isDeclineDirective(ack, identity), ack);
    assertFalse(FollowUpAnalyzer.isClearDirective(ack, identity), ack);
  }

  private MaintainerReplyService.ReplyTask mentionTask() {
    return new MaintainerReplyService.ReplyTask(
        "owner",
        "repo",
        42,
        12345L,
        67890L,
        "octocat",
        "OWNER",
        "@thrillhousebot is this safe?",
        "PR Title",
        "PR body",
        false,
        null,
        2000L,
        true,
        null);
  }

  /**
   * The commenter may address the bot, and GitHub confirms write access for every commenter whose
   * association could hold it, so the association a task carries still decides its directive.
   */
  private void authorize() {
    when(authorizer.isAuthorized(any(), any(), anyLong(), any(), any())).thenReturn(true);
    lenient()
        .when(authorizer.holdsWriteAccess(any(), any(), anyLong(), any(), any()))
        .thenAnswer(inv -> VerifiedWriters.mayHoldWriteAccess(inv.getArgument(4)));
  }

  @Test
  void unauthorizedRequestPostsNothing() {
    when(authorizer.isAuthorized(any(), any(), anyLong(), any(), any())).thenReturn(false);

    service.handle(reviewThreadTask(false));

    verifyNoInteractions(reviewClient, commentClient, replyAssistant);
    verify(authClient, never()).getAuthHeader(anyLong(), anyString());
  }

  @Test
  void aModelReplyThatOpensWithTheSummaryHeadingIsPostedSoThatItIsNotTheSummary() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(comment(99L, null, BOT, "**CRITICAL — possible NPE** on user lookup")));
    when(replyAssistant.reply(any(), any(), any(), any(), any()))
        .thenReturn(aiOk(PrSummaryGenerator.SUMMARY_HEADING + "\n\nNothing else changed."));

    service.handle(reviewThreadTask(false));

    var reply = ArgumentCaptor.forClass(GitHubReviewClient.ReplyToReviewCommentRequest.class);
    verify(reviewClient)
        .replyToReviewComment(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), eq(99L), reply.capture());
    assertFalse(ReviewContextLoader.isBotSummaryComment(reply.getValue().body()));
    assertEquals(
        "\\" + PrSummaryGenerator.SUMMARY_HEADING + "\n\nNothing else changed.",
        reply.getValue().body());
  }

  /** The comment that carries a refused review is told by its first line, which no reply has. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "%s\nThe answer.",
        "\n\n   %s\nThe answer.",
        "    %s\nThe answer.",
        "```\n%s\n```\nThe answer.",
        "> quoted\n%s\nThe answer.",
        "> ```\n%s\nThe answer.",
        "`%s`\nThe answer.",
        "\r%s\rThe answer."
      })
  void aReplyIsNeverReadAsTheCommentOfARefusedReview(String reply) {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(comment(99L, null, BOT, "**CRITICAL — possible NPE** on user lookup")));
    when(replyAssistant.reply(any(), any(), any(), any(), any()))
        .thenReturn(aiOk(reply.formatted(ReadBackMarkers.REFUSED_REVIEW)));

    service.handle(reviewThreadTask(false));

    var posted = ArgumentCaptor.forClass(GitHubReviewClient.ReplyToReviewCommentRequest.class);
    verify(reviewClient)
        .replyToReviewComment(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), eq(99L), posted.capture());
    assertTrue(posted.getValue().body().contains("The answer."));
    assertFalse(
        ReadBackMarkers.isRefusedReview(posted.getValue().body()), posted.getValue().body());
  }

  @Test
  void aReplyThatOpensWithTheSummaryHeadingIsNotPostedAsOne() {
    var heading = PrSummaryGenerator.SUMMARY_HEADING;

    for (var reply :
        List.of(
            heading + "\n\nHere it is again.",
            "\n  " + heading + "  \nmore",
            "> you asked\n> " + heading + "\n\n" + heading + "\ntext",
            heading + "\n" + heading + "\nonly the first line of text decides",
            heading)) {
      var posted = MaintainerReplyService.notTheSummary(reply);

      assertFalse(ReviewContextLoader.isBotSummaryComment(posted), posted);
      assertEquals(reply, posted.replaceFirst("\\\\#", "#"));
    }
    // Any other reply is posted as it is, the heading further down included.
    for (var reply : List.of("Answer.", "It reads:\n\n" + heading, "> " + heading + "\nNo.")) {
      assertSame(reply, MaintainerReplyService.notTheSummary(reply));
    }
  }

  // Every summary opens with its hidden marker, the branded one included, so a reply that opens
  // with the marker would be taken for the summary: the marker goes out as text.
  @Test
  void aReplyThatOpensWithTheSummaryMarkerIsNotPostedAsOne() {
    var marker = PrSummaryGenerator.SUMMARY_MARKER;

    for (var reply :
        List.of(
            marker + "\nThe answer, with no heading under it.",
            marker + "\n" + PrSummaryGenerator.ICON_SUMMARY_HEADING + "\n\nbody")) {
      var posted = MaintainerReplyService.notTheSummary(reply);

      assertFalse(ReviewContextLoader.isBotSummaryComment(posted), posted);
      assertTrue(posted.startsWith("&lt;!-- thrillhousebot:summary -->\n"), posted);
    }
  }

  // A reply that opens with the marker is no summary once the marker is text; a summary heading it
  // quotes further down is its own text and stays as it wrote it.
  @Test
  void aReplyThatOpensWithTheMarkerKeepsAHeadingItQuotesFurtherDown() {
    var marker = PrSummaryGenerator.SUMMARY_MARKER;
    var heading = PrSummaryGenerator.SUMMARY_HEADING;
    var reply = marker + "\nThe summary starts like this:\n\n" + heading + "\n\nand so on.";

    var posted = MaintainerReplyService.notTheSummary(reply);

    assertEquals(
        "&lt;!-- thrillhousebot:summary -->\nThe summary starts like this:\n\n"
            + heading
            + "\n\nand so on.",
        posted);
    assertFalse(ReviewContextLoader.isBotSummaryComment(posted), posted);
  }

  // The summary is told by its lines as String.lines() reads them, where a lone carriage return
  // ends a line too, so a reply is read by those same lines; its line breaks are kept as they are.
  @Test
  void aReplyWhoseLinesEndInALoneCarriageReturnIsNotPostedAsTheSummary() {
    var marker = PrSummaryGenerator.SUMMARY_MARKER;
    var heading = PrSummaryGenerator.SUMMARY_HEADING;

    for (var reply :
        List.of(
            marker + "\rThe answer, with no heading under it.",
            "\r" + heading + "\rtext",
            "> you asked\r\n" + heading + "\r\ntext")) {
      var posted = MaintainerReplyService.notTheSummary(reply);

      assertFalse(ReviewContextLoader.isBotSummaryComment(posted), posted);
      assertEquals(reply, posted.replaceFirst("\\\\#", "#").replaceFirst("^&lt;", "<"));
    }
  }

  @Test
  void aReplyIsPostedWithItsRunsOfCombiningMarksCut() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(comment(99L, null, BOT, "**CRITICAL — possible NPE** on user lookup")));
    when(replyAssistant.reply(any(), any(), any(), any(), any()))
        .thenReturn(aiOk("Because a" + "\u0301".repeat(200) + " can be null."));

    service.handle(reviewThreadTask(false));

    var reply = ArgumentCaptor.forClass(GitHubReviewClient.ReplyToReviewCommentRequest.class);
    verify(reviewClient)
        .replyToReviewComment(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), eq(99L), reply.capture());
    assertEquals(
        "Because a" + "\u0301".repeat(CombiningMarks.MAX_RUN) + " can be null.",
        reply.getValue().body());
  }

  @Test
  void replyOnBotThreadPostsAnswerWithFindingAndPriorRepliesAsContext() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(
                comment(99L, null, BOT, "**CRITICAL — possible NPE** on user lookup"),
                comment(500L, 99L, "maintainer", "are you sure?"),
                comment(1000L, 99L, "octocat", "Why is this flagged?")));
    when(replyAssistant.reply(any(), any(), any(), any(), any()))
        .thenReturn(aiOk("Because foo can be null."));

    service.handle(reviewThreadTask(false));

    var question = ArgumentCaptor.forClass(String.class);
    var prContext = ArgumentCaptor.forClass(String.class);
    var finding = ArgumentCaptor.forClass(String.class);
    var codeContext = ArgumentCaptor.forClass(String.class);
    var thread = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant)
        .reply(
            question.capture(),
            prContext.capture(),
            finding.capture(),
            codeContext.capture(),
            thread.capture());

    assertTrue(question.getValue().contains("Why is this flagged?"));
    assertTrue(finding.getValue().contains("possible NPE"), "finding carries the bot's comment");
    assertTrue(
        codeContext.getValue().contains("@@ -1 +1 @@"), "code context carries the diff hunk");
    // The prior maintainer reply is context; the triggering comment is shown only as the question.
    assertTrue(thread.getValue().contains("are you sure?"), "prior reply is in the thread");
    assertFalse(
        thread.getValue().contains("Why is this flagged?"),
        "triggering comment excluded from thread");

    var reply = ArgumentCaptor.forClass(GitHubReviewClient.ReplyToReviewCommentRequest.class);
    verify(reviewClient)
        .replyToReviewComment(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), eq(99L), reply.capture());
    assertEquals("Because foo can be null.", reply.getValue().body());
    verifyNoInteractions(commentClient);
  }

  // #1434: a thread reply waits until a batched review's pending review is submitted or discarded.
  @Test
  void aThreadReplyWaitsForAnOpenPendingReviewOnThePullRequest() throws Exception {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(comment(99L, null, BOT, "**CRITICAL — possible NPE** on user lookup")));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("Answer."));
    var hold = pendingReviewGuard.hold("owner", "repo", 42);

    var replying = Thread.ofVirtual().start(() -> service.handle(reviewThreadTask(false)));
    replying.join(Duration.ofMillis(300));

    assertTrue(replying.isAlive(), "the reply waits while the pending review is open");
    verify(reviewClient, never())
        .replyToReviewComment(any(), any(), any(), any(), anyInt(), anyLong(), any());
    hold.close();
    replying.join(Duration.ofSeconds(5));
    verify(reviewClient)
        .replyToReviewComment(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), eq(99L), any());
  }

  @Test
  void aThreadReplyIsPostedAnywayOnceTheWaitForThePendingReviewRunsOut() {
    var guard = new PendingReviewGuard(Duration.ofMillis(20));
    service =
        new MaintainerReplyService(
            authClient,
            authorizer,
            triggerDetector,
            reviewClient,
            commentClient,
            prClient,
            diffFormatter,
            replyAssistant,
            repoSettingsResolver,
            BotIdentity.from(null),
            TestResponseCaps.defaults(),
            reviewThreadService,
            config,
            tokenLedger,
            guard,
            findingStates);
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(comment(99L, null, BOT, "**CRITICAL — possible NPE** on user lookup")));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("Answer."));
    try (var _ = guard.hold("owner", "repo", 42)) {
      service.handle(reviewThreadTask(false));
    }

    verify(reviewClient)
        .replyToReviewComment(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), eq(99L), any());
  }

  // #950: the reply model reads a finding posted before the guard and echoes its vocabulary.
  @Test
  void replyIsScrubbedOfLearningIdsAndPromptSectionNames() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(
                comment(99L, null, BOT, "**MEDIUM — unpinned actions** see [L51]"),
                comment(1000L, 99L, "octocat", "Why is this flagged?")));
    when(replyAssistant.reply(any(), any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                "The policy decided elsewhere (e.g. [L51], which cites the release pipeline)"
                    + " covers images only; line 16 of the config-key definition section agrees."));

    service.handle(reviewThreadTask(false));

    var reply = ArgumentCaptor.forClass(GitHubReviewClient.ReplyToReviewCommentRequest.class);
    verify(reviewClient)
        .replyToReviewComment(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), eq(99L), reply.capture());
    assertEquals(
        "The policy decided elsewhere (e.g. a maintainer's earlier decision, which cites the"
            + " release pipeline) covers images only; line 16 of the configuration code agrees.",
        reply.getValue().body());
  }

  // #950: the reply scrub keeps a real file of this pull request named like the prompt's example
  // locator — the thread's file on a thread reply, the pull request's files on a mention.
  @Test
  void replyScrubKeepsTheThreadsOwnFileAndOnlyThat() {
    authorize();
    String answer = "Line 3 of path/to/File.java is fine.";
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk(answer));

    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(
                GitHubReviewClient.PullRequestComment.builder(99L)
                    .path("path/to/File.java")
                    .body("**LOW — x**")
                    .user(new GitHubReviewClient.ReviewResponse.User(BOT))
                    .build(),
                comment(1000L, 99L, "octocat", "Why?")));
    service.handle(reviewThreadTask(false));

    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(
                GitHubReviewClient.PullRequestComment.builder(99L)
                    .path(null)
                    .body("**LOW — x**")
                    .user(new GitHubReviewClient.ReviewResponse.User(BOT))
                    .build(),
                comment(1000L, 99L, "octocat", "Why?")));
    service.handle(reviewThreadTask(false));

    // Root not found, answered because the bot was mentioned: no path is known to be real.
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of());
    service.handle(reviewThreadTask(true));

    var reply = ArgumentCaptor.forClass(GitHubReviewClient.ReplyToReviewCommentRequest.class);
    verify(reviewClient, times(3))
        .replyToReviewComment(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), eq(99L), reply.capture());
    assertEquals(
        // The placeholder is posted with its "<" escaped, so it shows instead of reading as a tag.
        List.of(answer, "Line 3 of &lt;path> is fine.", "Line 3 of &lt;path> is fine."),
        reply.getAllValues().stream()
            .map(GitHubReviewClient.ReplyToReviewCommentRequest::body)
            .toList());
  }

  @Test
  void mentionReplyScrubKeepsAFileOfThePullRequest() {
    authorize();
    when(prClient.getPullRequestFiles(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(fileDiff("path/to/File.java", "@@ -1 +1 @@\n-a\n+b", 1)));
    when(diffFormatter.reviewableFiles(any(), any())).thenReturn(List.of());
    when(diffFormatter.buildDiffStringWithStats(any(), any()))
        .thenReturn(new ReviewDiffFormatter.FormattedDiff("diff --git a/x b/x", 0));
    when(replyAssistant.reply(any(), any(), any(), any(), any()))
        .thenReturn(aiOk("path/to/File.java is fine; [L7] still applies."));

    service.handle(mentionTask());

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(
        "path/to/File.java is fine; a maintainer's earlier decision still applies.",
        body.getValue().body());
  }

  @Test
  void replyOnHumanThreadWithoutMentionPostsNothing() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(
                comment(99L, null, "someone", "I think this is wrong"),
                comment(1000L, 99L, "octocat", "Why is this flagged?")));

    service.handle(reviewThreadTask(false));

    verifyNoInteractions(replyAssistant);
    verify(reviewClient, never())
        .replyToReviewComment(any(), any(), any(), any(), anyInt(), anyLong(), any());
  }

  @Test
  void replyOnHumanThreadWithMentionStillAnswers() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(comment(99L, null, "someone", "what does the bot think?")));
    when(replyAssistant.reply(any(), any(), any(), any(), any()))
        .thenReturn(aiOk("My take: looks fine."));

    service.handle(reviewThreadTask(true));

    // No bot finding to cite, but the explicit mention still gets answered.
    var finding = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), finding.capture(), any(), any());
    assertTrue(finding.getValue() == null || finding.getValue().isEmpty());
    verify(reviewClient)
        .replyToReviewComment(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), eq(99L), any());
  }

  @Test
  void mentionFetchesDiffAndPostsIssueComment() {
    authorize();
    when(prClient.getPullRequestFiles(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of());
    when(diffFormatter.reviewableFiles(any(), any())).thenReturn(List.of());
    when(diffFormatter.buildDiffStringWithStats(any(), any()))
        .thenReturn(new ReviewDiffFormatter.FormattedDiff("diff --git a/Foo b/Foo", 0));
    when(replyAssistant.reply(any(), any(), any(), any(), any()))
        .thenReturn(aiOk("It is safe because..."));

    service.handle(mentionTask());

    var codeContext = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), any(), codeContext.capture(), any());
    assertTrue(codeContext.getValue().contains("diff --git"));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals("It is safe because...", body.getValue().body());
    verifyNoInteractions(reviewClient);
  }

  @Test
  void blankAssistantReplyPostsNothing() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(comment(99L, null, BOT, "**HIGH — bug**")));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("   "));

    service.handle(reviewThreadTask(false));

    verify(reviewClient, never())
        .replyToReviewComment(any(), any(), any(), any(), anyInt(), anyLong(), any());
  }

  @Test
  void assistantFailureIsSwallowed() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(comment(99L, null, BOT, "**HIGH — bug**")));
    when(replyAssistant.reply(any(), any(), any(), any(), any()))
        .thenThrow(new RuntimeException("model down"));

    assertDoesNotThrow(() -> service.handle(reviewThreadTask(false)));

    verify(reviewClient, never())
        .replyToReviewComment(any(), any(), any(), any(), anyInt(), anyLong(), any());
  }

  @Test
  void truncatedReplyIsSwallowedRatherThanPostedHalfWritten() {
    // #497: same swallow as any other failure, but reached by a distinct path — the reply was cut
    // at the model's cap, not rejected by the provider, and the log says so.
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(comment(99L, null, BOT, "**HIGH — bug**")));
    when(replyAssistant.reply(any(), any(), any(), any(), any()))
        .thenReturn(aiTruncated("You are right that the retry loop"));

    assertDoesNotThrow(() -> service.handle(reviewThreadTask(false)));

    verify(reviewClient, never())
        .replyToReviewComment(any(), any(), any(), any(), anyInt(), anyLong(), any());
  }

  // #1175: a reply that spent its whole cap reasoning is repeated once, as on the review path.
  @Test
  void aReplyThatReasonedItsCapAwayIsRepeatedOnceAndPosted() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(comment(99L, null, BOT, "**HIGH — bug**")));
    when(replyAssistant.reply(any(), any(), any(), any(), any()))
        .thenReturn(aiReasonedAway(1000, 8192), aiOk("Because foo can be null."));

    service.handle(reviewThreadTask(false));

    verify(replyAssistant, times(2)).reply(any(), any(), any(), any(), any());
    var reply = ArgumentCaptor.forClass(GitHubReviewClient.ReplyToReviewCommentRequest.class);
    verify(reviewClient)
        .replyToReviewComment(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), eq(99L), reply.capture());
    assertEquals("Because foo can be null.", reply.getValue().body());
    assertEquals(0, tokenLedger.tokensSpent(-1), "the reply's entry is dropped when it ends");
  }

  @Test
  void aCutReplyIsNotRepeatedOnceItReachedTheSpendCeiling() {
    when(reviewConfig.maxTokensPerReview()).thenReturn(9000L);
    tokenLedger = new ReviewTokenLedger(config);
    when(diffFormatter.withheld(any())).thenReturn(WithheldFiles.Globs.NONE);
    service = serviceWith(diffFormatter);
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(comment(99L, null, BOT, "**HIGH — bug**")));
    when(replyAssistant.reply(any(), any(), any(), any(), any()))
        .thenReturn(aiReasonedAway(1000, 8192));

    service.handle(reviewThreadTask(false));

    verify(replyAssistant, times(1)).reply(any(), any(), any(), any(), any());
    verify(reviewClient, never())
        .replyToReviewComment(any(), any(), any(), any(), anyInt(), anyLong(), any());
  }

  @Test
  void mentionInlineCommentWithoutResolvableRootPostsNothing() {
    authorize();
    // reviewThread mention with no in_reply_to root id — nothing to reply under.
    var task =
        new MaintainerReplyService.ReplyTask(
            "owner",
            "repo",
            42,
            12345L,
            67890L,
            "octocat",
            "OWNER",
            "@thrillhousebot wat",
            "t",
            "b",
            true,
            null,
            7L,
            true,
            "@@ hunk");

    service.handle(task);

    verifyNoInteractions(replyAssistant);
    verify(reviewClient, never())
        .replyToReviewComment(any(), any(), any(), any(), anyInt(), anyLong(), any());
  }

  @Test
  void listCommentsFailureStillAnswersAnExplicitMention() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenThrow(new RuntimeException("GitHub 503"));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("Still here."));

    service.handle(reviewThreadTask(true));

    // The root could not be loaded, but the explicit mention is still answered (finding is empty).
    verify(reviewClient)
        .replyToReviewComment(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), eq(99L), any());
  }

  @Test
  void mentionStillRepliesWhenDiffFetchFailsAndPrContextIsBlank() {
    authorize();
    when(prClient.getPullRequestFiles(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenThrow(new RuntimeException("files 500"));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("Answer."));

    // Null title and description exercise the blank-PR-context branches.
    var task =
        new MaintainerReplyService.ReplyTask(
            "owner",
            "repo",
            42,
            12345L,
            67890L,
            "octocat",
            "OWNER",
            "@thrillhousebot hi",
            null,
            null,
            false,
            null,
            2000L,
            true,
            null);

    service.handle(task);

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals("Answer.", body.getValue().body());
    verify(diffFormatter, never())
        .buildDiffStringWithStats(any(), any()); // never reached — fetch threw first
  }

  @Test
  void postFailureIsSwallowedByOuterHandler() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(comment(99L, null, BOT, "**HIGH — bug**")));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("answer"));
    doThrow(new RuntimeException("GitHub 422"))
        .when(reviewClient)
        .replyToReviewComment(any(), any(), any(), any(), anyInt(), anyLong(), any());

    // The post itself blowing up must be swallowed by handle()'s outer guard.
    assertDoesNotThrow(() -> service.handle(reviewThreadTask(false)));
  }

  @Test
  void mentionWithBlankReplyPostsNothing() {
    authorize();
    when(prClient.getPullRequestFiles(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of());
    when(diffFormatter.reviewableFiles(any(), any())).thenReturn(List.of());
    when(diffFormatter.buildDiffStringWithStats(any(), any()))
        .thenReturn(new ReviewDiffFormatter.FormattedDiff("diff", 0));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk(""));

    service.handle(mentionTask());

    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void botThreadReplyWithNullDiffHunkSendsEmptyCodeContext() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(comment(99L, null, BOT, "**HIGH — bug**")));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("ok"));
    var task =
        new MaintainerReplyService.ReplyTask(
            "owner", "repo", 42, 12345L, 67890L, "octocat", "OWNER", "why?", "t", "b", true, 99L,
            1000L, false, null);

    service.handle(task);

    var codeContext = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), any(), codeContext.capture(), any());
    assertTrue(codeContext.getValue().isEmpty(), "null diff hunk yields empty code context");
    verify(reviewClient)
        .replyToReviewComment(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), eq(99L), any());
  }

  @Test
  void threadRenderingSkipsOtherThreadsAndHandlesAnonymousReplies() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(
                comment(99L, null, BOT, "**finding**"),
                commentNoUser(500L, 99L, "anon reply"), // no user object → rendered as @unknown
                comment(600L, 77L, "x", "different thread reply"), // belongs to another root (77)
                comment(1000L, 99L, "octocat", "Why?"))); // the triggering comment
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("ok"));

    service.handle(reviewThreadTask(false));

    var thread = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), any(), any(), thread.capture());
    assertTrue(thread.getValue().contains("@unknown"), "anonymous reply rendered as @unknown");
    assertTrue(thread.getValue().contains("anon reply"));
    assertFalse(
        thread.getValue().contains("different thread"), "a reply on another root is excluded");
    assertFalse(thread.getValue().contains("Why?"), "triggering comment excluded");
    verify(reviewClient)
        .replyToReviewComment(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), eq(99L), any());
  }

  @Test
  void rootWithNullAuthorIsNotTreatedAsBotThread() {
    authorize();
    // The root exists but its author is unknown (e.g. deleted account): it must not count as the
    // bot's thread, so an unmentioned reply on it is left alone.
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(commentNoUser(99L, null, "author is null")));

    service.handle(reviewThreadTask(false));

    verifyNoInteractions(replyAssistant);
    verify(reviewClient, never())
        .replyToReviewComment(any(), any(), any(), any(), anyInt(), anyLong(), any());
  }

  @Test
  void nullAssistantReplyPostsNothing() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(comment(99L, null, BOT, "**HIGH — bug**")));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(null);

    service.handle(reviewThreadTask(false));

    verify(reviewClient, never())
        .replyToReviewComment(any(), any(), any(), any(), anyInt(), anyLong(), any());
  }

  @Test
  void findRootScansPastNonMatchingComments() {
    authorize();
    // The root is not first in the list, so the id filter must skip a non-matching comment first.
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(
                comment(500L, 88L, "x", "unrelated thread"),
                comment(99L, null, BOT, "**finding**")));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("ok"));

    service.handle(reviewThreadTask(false));

    verify(reviewClient)
        .replyToReviewComment(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), eq(99L), any());
  }

  @Test
  void blankButNonNullPrContextFieldsAreOmitted() {
    authorize();
    when(prClient.getPullRequestFiles(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of());
    when(diffFormatter.reviewableFiles(any(), any())).thenReturn(List.of());
    when(diffFormatter.buildDiffStringWithStats(any(), any()))
        .thenReturn(new ReviewDiffFormatter.FormattedDiff("d", 0));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("ok"));
    // Whitespace-only (non-null) title and description exercise the !isBlank() branch.
    var task =
        new MaintainerReplyService.ReplyTask(
            "owner",
            "repo",
            42,
            12345L,
            67890L,
            "octocat",
            "OWNER",
            "@thrillhousebot hi",
            "   ",
            "   ",
            false,
            null,
            2000L,
            true,
            null);

    service.handle(task);

    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), any());
  }

  // A file reviewable under the (empty) global list but excluded only by a per-repo pattern: its
  // patch must not reach the model. Uses a real formatter so the actual glob filtering is
  // exercised.
  @Test
  void mentionExcludesFileMatchedOnlyByPerRepoIgnorePattern() {
    authorize();
    // Empty global ignore list: secret.txt is reviewable globally, excluded only per-repo.
    var realService = serviceWith(new ReviewDiffFormatter(List.of(), 5000));
    when(prClient.getPullRequestFiles(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(
                fileDiff("src/Foo.java", "@@ -1 +1 @@\n-old\n+VISIBLE_CHANGE", 1),
                fileDiff("vendor/secret.txt", "@@ -0,0 +1 @@\n+TOPSECRET_VENDORED_KEY", 1)));
    when(repoSettingsResolver.resolve(eq("owner"), eq("repo"), any(), anyLong()))
        .thenReturn(new RepoSettings(List.of("vendor/**"), List.of(), "src"));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("Answer."));

    realService.handle(mentionTask());

    var codeContext = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), any(), codeContext.capture(), any());
    assertTrue(
        codeContext.getValue().contains("VISIBLE_CHANGE"), "reviewable file's patch is sent");
    assertFalse(
        codeContext.getValue().contains("TOPSECRET_VENDORED_KEY"),
        "per-repo-ignored file's patch must not reach the model");
  }

  // A repository that declares no config resolves to the global list only — behaves exactly as
  // before, so a globally-reviewable file's patch is still sent.
  @Test
  void mentionWithNoRepoConfigSendsGloballyReviewableFile() {
    authorize();
    var realService = serviceWith(new ReviewDiffFormatter(List.of(), 5000));
    when(prClient.getPullRequestFiles(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(fileDiff("vendor/secret.txt", "@@ -0,0 +1 @@\n+TOPSECRET_VENDORED_KEY", 1)));
    // No repo config: resolver returns EMPTY (the default mock returns null → SoftLoaders → EMPTY).
    when(repoSettingsResolver.resolve(eq("owner"), eq("repo"), any(), anyLong()))
        .thenReturn(RepoSettings.EMPTY);
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("Answer."));

    realService.handle(mentionTask());

    var codeContext = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), any(), codeContext.capture(), any());
    assertTrue(
        codeContext.getValue().contains("TOPSECRET_VENDORED_KEY"),
        "with no per-repo ignore, a globally-reviewable file is still sent (behaves as before)");
  }

  // A diff over max-diff-lines must produce a reply that discloses the omission — the surface could
  // not say so before. Real formatter with a tiny line cap forces truncation.
  @Test
  void mentionDisclosesTruncationOnLargePr() {
    authorize();
    // A 3-line cap against two multi-line files forces at least one omitted file.
    var realService = serviceWith(new ReviewDiffFormatter(List.of(), 3));
    when(prClient.getPullRequestFiles(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(
                fileDiff("src/A.java", "@@ -1 +1 @@\n-a\n+aa\n+aaa\n+aaaa", 3),
                fileDiff("src/B.java", "@@ -1 +1 @@\n-b\n+bb\n+bbb\n+bbbb", 3),
                fileDiff("src/C.java", "@@ -1 +1 @@\n-c\n+cc\n+ccc\n+cccc", 3)));
    when(repoSettingsResolver.resolve(eq("owner"), eq("repo"), any(), anyLong()))
        .thenReturn(RepoSettings.EMPTY);
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("Answer."));

    realService.handle(mentionTask());

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertTrue(
        body.getValue().body().contains("partial coverage"),
        "a truncated diff must disclose the omission in the posted reply");
  }

  private MaintainerReplyService.ReplyTask mentionTask(String question) {
    return mentionTask(question, "OWNER");
  }

  private MaintainerReplyService.ReplyTask mentionTask(String question, String authorAssociation) {
    return new MaintainerReplyService.ReplyTask(
        "owner",
        "repo",
        42,
        12345L,
        67890L,
        "octocat",
        authorAssociation,
        question,
        "PR Title",
        "PR body",
        false,
        null,
        2000L,
        true,
        null);
  }

  @Test
  void clearDirectiveIsAcknowledgedDeterministicallyWithoutTheAssistant() {
    authorize();

    service.handle(
        mentionTask("@thrillhousebot resolved `src/A.java:10` — SQL injection, fixed in abc123"));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(MaintainerReplyService.CLEAR_DIRECTIVE_ACK, body.getValue().body());
    verifyNoInteractions(replyAssistant, prClient);
  }

  private static FindingLedger.Row storedFinding(
      String file, int line, String title, String status) {
    return new FindingLedger.Row(
        title,
        new FindingLedger.Subject(file, line, "medium", "high", title, null),
        null,
        null,
        new FindingLedger.Status(status, null, null, null),
        null);
  }

  private String ackFor(String question, FindingLedger.Row... rows) {
    authorize();
    var stored = new LinkedHashMap<String, FindingLedger.Row>();
    for (var row : rows) {
      stored.put(row.key(), row);
    }
    when(findingStates.load(new RepoScope(12345L, 67890L), 42)).thenReturn(stored);

    service.handle(mentionTask(question));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    return body.getValue().body();
  }

  @Test
  void theClearAcknowledgementNamesTheFindingsTheCommentMatched() {
    var ack =
        ackFor(
            "@thrillhousebot resolved `src/A.java:10` — SQL injection",
            storedFinding("src/A.java", 10, "SQL injection", "open"));

    assertTrue(ack.startsWith("The next review will close these"), ack);
    assertTrue(ack.contains("- `src/A.java:10` — SQL injection"), ack);
    assertTrue(ack.endsWith("Anything not matched stays open."), ack);
  }

  // The command the agent block posts for a path holding a pipe, copied from its source.
  @Test
  void theClearAcknowledgementReadsAPathPostedAsACodeElement() {
    var name = MarkdownSafe.codeSpan("src/a|b.java:10");
    var ack =
        ackFor(
            "@thrillhousebot resolved " + name + " — SQL injection",
            storedFinding("src/a|b.java", 10, "SQL injection", "open"));

    assertTrue(ack.startsWith("The next review will close these"), ack);
    assertTrue(ack.contains("- " + name + " — SQL injection"), ack);
  }

  // Two open findings posted as one name with one title: the comment names neither.
  @Test
  void theAcknowledgementMatchesNoFindingItCannotTellApart() {
    var ack =
        ackFor(
            "@thrillhousebot resolved `src/ab.java:10` — SQL injection",
            storedFinding("src/a\u200Bb.java", 10, "SQL injection", "open"),
            new FindingLedger.Row(
                "second",
                new FindingLedger.Subject(
                    "src/ab.java", 10, "medium", "high", "SQL injection", null),
                null,
                null,
                new FindingLedger.Status("open", null, null, null),
                null));

    assertTrue(ack.startsWith("This comment names no open finding on record"), ack);
  }

  // A finding on record that is no longer open still shares the name, as the review reads it.
  @Test
  void theAcknowledgementMatchesNoFindingItCannotTellApartFromAClosedOne() {
    var ack =
        ackFor(
            "@thrillhousebot resolved `src/ab.java:10` — SQL injection",
            storedFinding("src/a\u200Bb.java", 10, "SQL injection", "open"),
            new FindingLedger.Row(
                "second",
                new FindingLedger.Subject(
                    "src/ab.java", 10, "medium", "high", "SQL injection", null),
                null,
                null,
                new FindingLedger.Status("resolved", null, null, null),
                null),
            storedFinding(null, 10, "File-level finding", "resolved"));

    assertTrue(ack.startsWith("This comment names no open finding on record"), ack);
  }

  @Test
  void aParaphrasedTitleIsReportedUnmatchedWithTheTitleOnRecord() {
    var ack =
        ackFor(
            "@thrillhousebot resolved `src/A.java:10` — the query is built by hand",
            storedFinding("src/A.java", 10, "SQL injection", "open"));

    assertTrue(ack.startsWith("This comment names no open finding on record"), ack);
    assertTrue(
        ack.contains(
            """
            With the title on record:

            ```
            @thrillhousebot resolved `src/A.java:10` — SQL injection
            ```"""),
        ack);
  }

  @Test
  void aLocatorNoStoredFindingHasListsTheOpenFindings() {
    var ack =
        ackFor(
            "@thrillhousebot resolved src/B.java:3 — SQL injection",
            storedFinding("src/A.java", 10, "SQL injection", "open"));

    assertTrue(ack.contains("No finding is on record at:\n\n- `src/B.java:3`"), ack);
    assertTrue(ack.contains("@thrillhousebot resolved `src/A.java:10` — SQL injection"), ack);
  }

  @Test
  void theDeclineAcknowledgementSaysTheMatchedFindingsWillBeRecordedAsDeclined() {
    var ack =
        ackFor(
            "@thrillhousebot declined src/A.java:10 — SQL injection\nthe input is a constant",
            storedFinding("src/A.java", 10, "SQL injection", "open"));

    assertTrue(ack.startsWith("The next review will record these as declined"), ack);
  }

  @Test
  void withNothingOpenAndNothingNamedTheReplySaysSo() {
    var ack =
        ackFor(
            "@thrillhousebot resolved src/Other.java:99 — Unrelated",
            storedFinding("src/A.java", 10, "SQL injection", "resolved"));

    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        No finding is on record at:

        - `src/Other.java:99`""",
        ack);
  }

  @Test
  void aDirectiveNamingOnlyANonOpenFindingListsItWithItsStatusInsteadOfTheGeneralAck() {
    var ack =
        ackFor(
            "@thrillhousebot resolved src/A.java:10 — SQL injection",
            storedFinding("src/A.java", 10, "SQL injection", "resolved"));

    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by a `resolved` directive, but no longer open on record:

        - `src/A.java:10` — SQL injection (fixed or cleared)""",
        ack);
  }

  @Test
  void aDeclineDirectiveNamingOnlyANonOpenFindingListsItUnderDeclinedNonOpenHeading() {
    var ack =
        ackFor(
            "@thrillhousebot declined src/A.java:10 — SQL injection\nBy design.",
            storedFinding("src/A.java", 10, "SQL injection", "justified"));

    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by a `declined` directive, but no longer open on record:

        - `src/A.java:10` — SQL injection (declined)""",
        ack);
  }

  @Test
  void aStoredFindingWithNoFileOrTitleCannotBeNamed() {
    var ack =
        ackFor(
            "@thrillhousebot resolved src/A.java:10 — SQL injection",
            storedFinding(null, 10, "SQL injection", "open"),
            new FindingLedger.Row(
                "untitled",
                new FindingLedger.Subject("src/A.java", 10, "medium", "high", null, null),
                null,
                null,
                new FindingLedger.Status("open", null, null, null),
                null),
            storedFinding("src/A.java", 10, " ", "open"));

    assertTrue(ack.contains("On record without a title"), ack);
    assertFalse(ack.contains("The next review will"), ack);
  }

  @Test
  void aLongListOfMatchedFindingsIsRolledUp() {
    var comment = new StringBuilder("@thrillhousebot resolved");
    var rows = new FindingLedger.Row[DirectiveFeedback.MAX_LISTED + 2];
    for (var i = 0; i < rows.length; i++) {
      rows[i] = storedFinding("src/A.java", 100 + i, "Finding " + i + ".", "open");
      comment.append("\nsrc/A.java:").append(100 + i).append(" — Finding ").append(i).append('.');
    }

    var ack = ackFor(comment.toString(), rows);

    assertTrue(ack.contains("\n- and 2 more"), ack);
  }

  // #1652, step 3: one mention over a list of directives.
  @Test
  void aListOfDirectivesUnderOneMentionGetsTheirFormInsteadOfAModelReply() {
    var ack =
        ackFor(
            """
            @thrillhousebot

            - declined src/Foo.java:731 — false positive
            - declined src/Bar.java:12 — Lost update
            """,
            storedFinding("src/Foo.java", 731, "Missing null check", "open"),
            storedFinding("src/Bar.java", 12, "Lost update", "open"));

    assertEquals(
        """
        No directive in this comment can be read, so nothing in it will be cleared or declined. Each finding needs a line of its own that starts with the mention: `@thrillhousebot resolved <path>:<line> — <title>`, or `@thrillhousebot declined <path>:<line> — <title>` with the reason on the lines below it.

        For the findings it names:

        ```
        @thrillhousebot declined `src/Foo.java:731` — Missing null check
        <why this is not a problem>
        ```

        ```
        @thrillhousebot declined `src/Bar.java:12` — Lost update
        <why this is not a problem>
        ```""",
        ack);
    verifyNoInteractions(replyAssistant, prClient);
  }

  @Test
  void aListOfDirectivesIsAnsweredWithTheirFormWhenNothingIsOnRecordOrItCannotBeRead() {
    var list = "@thrillhousebot\n- resolved src/Foo.java:731 — gone\n- declined src/B.java:1 — x";
    var form = DirectiveFeedback.unreadDirectiveAck(BotIdentity.from(null));
    assertEquals(form, ackFor(list));

    when(findingStates.load(any(), anyInt())).thenThrow(new IllegalStateException("db down"));
    service.handle(mentionTask(list));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient, times(2))
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    var unread =
        "The findings on record could not be read just now, so this reply cannot say which ones the"
            + " comment names.";
    assertEquals(form + "\n\n" + unread, body.getValue().body());
    verifyNoInteractions(replyAssistant, prClient);
  }

  // What someone without write access is told does not depend on what is on record.
  @Test
  void aListOfDirectivesFromSomeoneWithoutWriteAccessReadsNoFinding() {
    authorize();
    when(authorizer.holdsWriteAccess("owner", "repo", 12345L, "octocat", "MEMBER"))
        .thenReturn(false);

    service.handle(
        mentionTask("@thrillhousebot\n- declined src/Foo.java:731 — false positive", "MEMBER"));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(
        MaintainerReplyService.declineDirectiveUnauthorizedAck(BotIdentity.from(null)),
        body.getValue().body());
    verifyNoInteractions(replyAssistant, prClient, findingStates);
  }

  @Test
  void aDirectiveThatNamesNoFindingListsTheOpenOnes() {
    var ack =
        ackFor(
            "@thrillhousebot declined the null check thing, it's by design",
            storedFinding("src/A.java", 10, "Missing null check", "open"));

    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Without a `path:line`, so matched to no finding. The lines below a `declined` one are read as its reason:

        - `declined the null check thing, it's by design`

        Open on record and not named here:

        ```
        @thrillhousebot declined `src/A.java:10` — Missing null check
        <why this is not a problem>
        ```

        Anything not matched stays open.""",
        ack);
  }

  @Test
  void nothingIsPromisedForADeclineThatNamesNothing() {
    var ack =
        ackFor(
            """
            @thrillhousebot declined:
            - src/A.java:10 — SQL injection
            """,
            storedFinding("src/A.java", 10, "SQL injection", "open"));

    assertFalse(ack.contains("The next review will"), ack);
    assertTrue(ack.contains("Read as part of the reason above it"), ack);
  }

  // #1652: a list beside a question goes to the model, which then has to know the findings.
  @Test
  void theModelIsGivenTheOpenFindingsAQuestionNames() {
    var question =
        """
        @thrillhousebot please decline these, both false positives:

        - declined src/A.java:10 — false positive
        - declined src/C.java:30 — false positive""";
    var stored =
        Map.of(
            "a", storedFinding("src/A.java", 10, "SQL in `{x}`\n for\t@octocat", "open"),
            "b", storedFinding("src/B.java", 20, "Race", "open"),
            "c", storedFinding("src/C.java", 30, "Leak", "resolved"),
            "d", storedFinding("src/C.java", 30, null, "open"));
    authorize();
    when(findingStates.load(new RepoScope(12345L, 67890L), 42)).thenReturn(stored);
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("Noted."));

    service.handle(mentionTask(question));

    var finding = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), finding.capture(), any(), any());
    assertEquals(
        PromptTemplateEscaper.escape(
            """
            Open findings of yours that the message names:
            - src/A.java:10 — SQL in `{x}` for @octocat"""),
        finding.getValue());
  }

  @Test
  void aMentionThatNamesNoLineReadsNoStoredFinding() {
    authorize();
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("Because."));

    service.handle(mentionTask("@thrillhousebot why? See https://example.com and src/A.java"));

    verify(replyAssistant).reply(any(), any(), eq(""), any(), any());
    verifyNoInteractions(findingStates);
  }

  @Test
  void theModelIsGivenNoFindingWithoutWriteAccessOrWhenNoneIsNamedOrReadable() {
    var question = "@thrillhousebot is src/A.java:10 right?";
    authorize();
    when(findingStates.load(any(), anyInt()))
        .thenReturn(Map.of("a", storedFinding("src/A.java", 10, "Race", "open")))
        .thenReturn(Map.of("b", storedFinding("src/B.java", 10, "Race", "open")))
        .thenThrow(new IllegalStateException("db down"));
    when(authorizer.holdsWriteAccess("owner", "repo", 12345L, "octocat", "MEMBER"))
        .thenReturn(false);
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("Yes."));

    service.handle(mentionTask(question, "MEMBER"));
    service.handle(mentionTask(question, "MEMBER"));
    service.handle(mentionTask(question, "MEMBER"));

    verify(replyAssistant, times(3)).reply(any(), any(), eq(""), any(), any());
  }

  @Test
  void unreadableFindingStatesAreSaidBesideTheGeneralAcknowledgement() {
    authorize();
    when(findingStates.load(any(), anyInt())).thenThrow(new IllegalStateException("db down"));

    service.handle(mentionTask("@thrillhousebot resolved src/A.java:10 — SQL injection"));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(
        MaintainerReplyService.CLEAR_DIRECTIVE_ACK
            + "\n\n"
            + MaintainerReplyService.RECORD_UNREAD_NOTE,
        body.getValue().body());
  }

  /**
   * An install whose GitHub App runs under a different login must have its own mention recognized
   * as the directive, and its acks must spell the directive with that login — telling a maintainer
   * to type {@code @thrillhousebot} on an install that never answers to it is dead advice (#679).
   */
  @Test
  void clearDirectiveIsRecognizedUnderACustomBotLogin() {
    authorize();
    var identity = BotIdentity.of("my-review-bot[bot]");
    var customService = serviceWith(diffFormatter, identity);

    customService.handle(mentionTask("@my-review-bot resolved, thanks"));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(
        MaintainerReplyService.clearDirectiveNoLocatorAck(identity), body.getValue().body());
    assertTrue(
        body.getValue().body().contains("`@my-review-bot resolved"),
        "the ack must spell the directive with the configured mention name");
    verifyNoInteractions(replyAssistant, prClient);
  }

  /**
   * The reply runs before any review, with no prior round loaded, so it cannot know whether a
   * locator matches a real finding — but a directive carrying no locator at all provably clears
   * nothing, and saying so beats leaving a maintainer who mistyped it to infer the failure from a
   * review that changes nothing.
   */
  @Test
  void clearDirectiveNamingNoLocatorSaysNothingWillBeCleared() {
    authorize();

    service.handle(mentionTask("@thrillhousebot resolved the null check thing, it's fine now"));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(
        MaintainerReplyService.clearDirectiveNoLocatorAck(BotIdentity.from(null)),
        body.getValue().body());
    assertTrue(
        body.getValue().body().contains("nothing will be cleared"),
        "the maintainer must not read this as a confirmation");
    verifyNoInteractions(replyAssistant, prClient);
  }

  /**
   * A digit-leading title after the separator is spelled exactly like a spaced line range, and the
   * reply path has no round loaded to tell them apart — but the clearing path does, by matching the
   * finding's title. The ack must name that ambiguity, not claim no finding was named (#653).
   */
  @Test
  void clearDirectiveReadingAsARangeNamesTheAmbiguityInsteadOfDenyingTheNaming() {
    authorize();

    service.handle(
        mentionTask("@thrillhousebot resolved src/A.java:1 — 2 call sites of this SQL injection"));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(
        MaintainerReplyService.CLEAR_DIRECTIVE_AMBIGUOUS_RANGE_ACK, body.getValue().body());
    assertFalse(
        body.getValue().body().contains("names no finding"),
        "the maintainer wrote a correct directive and must not be told otherwise");
    verifyNoInteractions(replyAssistant, prClient);
  }

  /**
   * The manual-trigger allowlist admits a commenter to the mention path whatever their {@code
   * author_association}, but the clearing path requires a write-capable one. The ack must not
   * promise a closure that gate will refuse.
   */
  @ParameterizedTest
  @ValueSource(strings = {"resolved", "declined"})
  void aDirectiveFromAMemberWithoutConfirmedWriteAccessIsToldItChangesNothing(String verb) {
    authorize();
    when(authorizer.holdsWriteAccess("owner", "repo", 12345L, "octocat", "MEMBER"))
        .thenReturn(false);

    service.handle(
        mentionTask("@thrillhousebot " + verb + " `src/A.java:10` — SQL injection", "MEMBER"));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(
        "resolved".equals(verb)
            ? MaintainerReplyService.clearDirectiveUnauthorizedAck(BotIdentity.from(null))
            : MaintainerReplyService.declineDirectiveUnauthorizedAck(BotIdentity.from(null)),
        body.getValue().body());
    verifyNoInteractions(replyAssistant, prClient, findingStates);
  }

  @Test
  void clearDirectiveFromACommenterWhoCannotClearSaysNothingWillBeCleared() {
    authorize();

    service.handle(
        mentionTask("@thrillhousebot resolved `src/A.java:10` — SQL injection", "CONTRIBUTOR"));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(
        MaintainerReplyService.clearDirectiveUnauthorizedAck(BotIdentity.from(null)),
        body.getValue().body());
    assertTrue(
        body.getValue().body().contains("nothing will be cleared"),
        "the commenter must not read this as a promise the finding closes");
    verifyNoInteractions(replyAssistant, prClient);
  }

  @Test
  void clearDirectiveAckNeverClaimsAClearingAlreadyHappened() {
    // The ack states what the next review will evaluate; it must not report an outcome it cannot
    // know, and must not open with a bare confirmation.
    for (var ack :
        List.of(
            MaintainerReplyService.CLEAR_DIRECTIVE_ACK,
            MaintainerReplyService.clearDirectiveNoLocatorAck(BotIdentity.from(null)),
            MaintainerReplyService.CLEAR_DIRECTIVE_AMBIGUOUS_RANGE_ACK,
            MaintainerReplyService.clearDirectiveUnauthorizedAck(BotIdentity.from(null)))) {
      assertFalse(ack.startsWith("Noted"), ack);
      assertFalse(ack.contains("has been cleared"), ack);
      assertFalse(ack.contains("is cleared"), ack);
    }
  }

  /**
   * The decline directive is an instruction the review path acts on, exactly like the clear
   * directive (#709): it draws a deterministic acknowledgement, never an assistant answer that
   * could overstate or contradict what the next review does with it.
   */
  @Test
  void declineDirectiveIsAcknowledgedDeterministicallyWithoutTheAssistant() {
    authorize();

    service.handle(
        mentionTask(
            """
            @thrillhousebot declined `src/A.java:10` — SQL injection

            The column name comes from an allow-list, never from the request.
            """));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(MaintainerReplyService.DECLINE_DIRECTIVE_ACK, body.getValue().body());
    verifyNoInteractions(replyAssistant, prClient);
  }

  @Test
  void declineDirectiveNamingNoLocatorSaysNothingWillBeDeclined() {
    authorize();

    service.handle(mentionTask("@thrillhousebot declined the null check thing, it's by design"));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(
        MaintainerReplyService.declineDirectiveNoLocatorAck(BotIdentity.from(null)),
        body.getValue().body());
    assertTrue(
        body.getValue().body().contains("nothing will be declined"),
        "the maintainer must not read this as a confirmation");
    verifyNoInteractions(replyAssistant, prClient);
  }

  @Test
  void declineDirectiveReadingAsARangeNamesTheAmbiguityInsteadOfDenyingTheNaming() {
    authorize();

    service.handle(
        mentionTask("@thrillhousebot declined src/A.java:1 — 2 call sites of this SQL injection"));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(
        MaintainerReplyService.DECLINE_DIRECTIVE_AMBIGUOUS_RANGE_ACK, body.getValue().body());
    verifyNoInteractions(replyAssistant, prClient);
  }

  @Test
  void declineDirectiveFromACommenterWhoCannotDeclineSaysNothingWillBeDeclined() {
    authorize();

    service.handle(
        mentionTask("@thrillhousebot declined `src/A.java:10` — SQL injection", "CONTRIBUTOR"));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(
        MaintainerReplyService.declineDirectiveUnauthorizedAck(BotIdentity.from(null)),
        body.getValue().body());
    assertTrue(
        body.getValue().body().contains("nothing will be declined"),
        "the commenter must not read this as a promise the decline is recorded");
    verifyNoInteractions(replyAssistant, prClient);
  }

  @Test
  void declineDirectiveIsRecognizedUnderACustomBotLogin() {
    authorize();
    var identity = BotIdentity.of("my-review-bot[bot]");
    var customService = serviceWith(diffFormatter, identity);

    customService.handle(mentionTask("@my-review-bot declined, it is by design"));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(
        MaintainerReplyService.declineDirectiveNoLocatorAck(identity), body.getValue().body());
    assertTrue(
        body.getValue().body().contains("`@my-review-bot declined"),
        "the ack must spell the directive with the configured mention name");
    verifyNoInteractions(replyAssistant, prClient);
  }

  @Test
  void declineDirectiveAckNeverClaimsADeclineAlreadyHappened() {
    for (var ack :
        List.of(
            MaintainerReplyService.DECLINE_DIRECTIVE_ACK,
            MaintainerReplyService.declineDirectiveNoLocatorAck(BotIdentity.from(null)),
            MaintainerReplyService.DECLINE_DIRECTIVE_AMBIGUOUS_RANGE_ACK,
            MaintainerReplyService.declineDirectiveUnauthorizedAck(BotIdentity.from(null)))) {
      assertFalse(ack.startsWith("Noted"), ack);
      assertFalse(ack.contains("has been declined"), ack);
      assertFalse(ack.contains("is declined"), ack);
      assertFalse(ack.contains("reason holds"), ack);
    }
  }

  @Test
  void anOrdinaryMentionStillGetsAnAssistantAnswer() {
    authorize();
    when(prClient.getPullRequestFiles(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(fileDiff("src/A.java", "@@ -1 +1 @@\n-a\n+aa", 1)));
    when(repoSettingsResolver.resolve(eq("owner"), eq("repo"), any(), anyLong()))
        .thenReturn(RepoSettings.EMPTY);
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("Answer."));

    service.handle(mentionTask("@thrillhousebot did you resolve this already?"));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals("Answer.", body.getValue().body());
  }

  @Test
  void theMixedAcknowledgementListsResolvedAndDeclinedUnderSeparateHeadings() {
    var ack =
        ackFor(
            """
            @thrillhousebot resolved `src/R1.java:10` — Resolved one
            Fixed in commit 1.

            @thrillhousebot declined `src/D1.java:20` — Declined one
            Checked by caller.

            @thrillhousebot resolved `src/R2.java:30` — Resolved two
            Fixed in commit 2.

            @thrillhousebot declined `src/D2.java:40` — Declined two
            Accepted risk.
            """,
            storedFinding("src/R1.java", 10, "Resolved one", "open"),
            storedFinding("src/D1.java", 20, "Declined one", "open"),
            storedFinding("src/R2.java", 30, "Resolved two", "open"),
            storedFinding("src/D2.java", 40, "Declined two", "open"));

    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/R1.java:10` — Resolved one
        - `src/R2.java:30` — Resolved two

        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/D1.java:20` — Declined one
        - `src/D2.java:40` — Declined two

        Anything not matched stays open.""",
        ack);
  }

  @Test
  void theMixedAcknowledgementHandlesDeclinedMatchedAndResolvedLocatorOnly() {
    var ack =
        ackFor(
            """
            @thrillhousebot resolved `src/R1.java:10` — paraphrased title
            @thrillhousebot declined `src/D1.java:20` — Declined one
            Accepted risk.
            """,
            storedFinding("src/R1.java", 10, "Resolved one", "open"),
            storedFinding("src/D1.java", 20, "Declined one", "open"));
    assertEquals(
        """
        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/D1.java:20` — Declined one

        Named by `path:line` but not by title, so not matched. With the title on record:

        ```
        @thrillhousebot resolved `src/R1.java:10` — Resolved one
        ```

        Anything not matched stays open.""",
        ack);
  }

  @Test
  void theMixedAcknowledgementFavorsDeclinedOnConflict() {
    var ack =
        ackFor(
            """
            @thrillhousebot resolved `src/A.java:10` — SQL injection
            @thrillhousebot declined `src/A.java:10` — SQL injection
            Allow-list enforced.
            @thrillhousebot resolved `src/B.java:20` — Missing null check
            """,
            storedFinding("src/A.java", 10, "SQL injection", "open"),
            storedFinding("src/B.java", 20, "Missing null check", "open"));
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/B.java:20` — Missing null check

        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/A.java:10` — SQL injection

        Anything not matched stays open.""",
        ack);
  }

  @Test
  void mixedDirectivesNamingNothingOnRecordAreEachAnswered() {
    var ack =
        ackFor(
            """
            @thrillhousebot resolved `src/A.java:10` — SQL injection
            @thrillhousebot declined `src/B.java:20` — Missing null check
            Accepted risk.
            """,
            storedFinding("src/C.java", 30, "Unrelated", "resolved"));

    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        No finding is on record at:

        - `src/A.java:10`
        - `src/B.java:20`""",
        ack);
  }

  @Test
  void mixedDirectiveNamingOnlyNonOpenFindingsListsEachUnderItsVerbInsteadOfMixedFallback() {
    var ack =
        ackFor(
            """
            @thrillhousebot resolved `src/A.java:10` — SQL injection
            @thrillhousebot declined `src/B.java:20` — Missing null check
            Accepted risk.
            """,
            storedFinding("src/A.java", 10, "SQL injection", "resolved"),
            storedFinding("src/B.java", 20, "Missing null check", "justified"));

    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by a `resolved` directive, but no longer open on record:

        - `src/A.java:10` — SQL injection (fixed or cleared)

        Named by a `declined` directive, but no longer open on record:

        - `src/B.java:20` — Missing null check (declined)""",
        ack);
  }

  @Test
  void mixedDirectiveNamingNoLocatorSaysNothingWillBeClearedOrDeclined() {
    authorize();

    service.handle(
        mentionTask(
            "@thrillhousebot resolved the null check\n@thrillhousebot declined the other one"));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(
        MaintainerReplyService.mixedDirectiveNoLocatorAck(BotIdentity.from(null)),
        body.getValue().body());
    verifyNoInteractions(replyAssistant, prClient);
  }

  @Test
  void mixedDirectiveIsRecognizedUnderACustomBotLogin() {
    authorize();
    var identity = BotIdentity.of("my-review-bot[bot]");
    var customService = serviceWith(diffFormatter, identity);

    customService.handle(mentionTask("@my-review-bot resolved this\n@my-review-bot declined that"));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(
        MaintainerReplyService.mixedDirectiveNoLocatorAck(identity), body.getValue().body());
    assertTrue(body.getValue().body().contains("`@my-review-bot resolved"));
    assertTrue(body.getValue().body().contains("`@my-review-bot declined"));
    verifyNoInteractions(replyAssistant, prClient);
  }

  @Test
  void mixedDirectiveReadingAsARangeNamesTheAmbiguity() {
    authorize();

    service.handle(
        mentionTask(
            """
            @thrillhousebot resolved src/A.java:1 — 2 call sites of this SQL injection
            @thrillhousebot declined src/B.java:2 — 3 callers already check
            """));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(
        MaintainerReplyService.MIXED_DIRECTIVE_AMBIGUOUS_RANGE_ACK, body.getValue().body());
    verifyNoInteractions(replyAssistant, prClient);
  }

  @Test
  void mixedDirectiveFromACommenterWithoutWriteAccessSaysNothingWillBeClearedOrDeclined() {
    authorize();

    service.handle(
        mentionTask(
            """
            @thrillhousebot resolved `src/A.java:10` — SQL injection
            @thrillhousebot declined `src/B.java:20` — Missing null check
            """,
            "CONTRIBUTOR"));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), body.capture());
    assertEquals(
        MaintainerReplyService.mixedDirectiveUnauthorizedAck(BotIdentity.from(null)),
        body.getValue().body());
    verifyNoInteractions(replyAssistant, prClient, findingStates);
  }

  @Test
  void mixedDirectiveAckNeverClaimsAnActionAlreadyHappened() {
    for (var ack :
        List.of(
            MaintainerReplyService.MIXED_DIRECTIVE_ACK,
            MaintainerReplyService.mixedDirectiveNoLocatorAck(BotIdentity.from(null)),
            MaintainerReplyService.MIXED_DIRECTIVE_AMBIGUOUS_RANGE_ACK,
            MaintainerReplyService.mixedDirectiveUnauthorizedAck(BotIdentity.from(null)))) {
      assertFalse(ack.startsWith("Noted"), ack);
      assertFalse(ack.contains("has been cleared"), ack);
      assertFalse(ack.contains("has been declined"), ack);
      assertFalse(ack.contains("is cleared"), ack);
      assertFalse(ack.contains("is declined"), ack);
      assertFalse(ack.contains("reason holds"), ack);
    }
  }

  /** A reply on thread 99, a finding on {@code path}, whose comment carries {@code hunk}. */
  private MaintainerReplyService.ReplyTask replyOnThreadOf(String path, String hunk) {
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(
                GitHubReviewClient.PullRequestComment.builder(99L)
                    .path(path)
                    .body("**HIGH — finding**")
                    .user(new GitHubReviewClient.ReviewResponse.User(BOT))
                    .build()));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("An answer."));
    return new MaintainerReplyService.ReplyTask(
        "owner",
        "repo",
        42,
        12345L,
        67890L,
        "octocat",
        "OWNER",
        "Why is this flagged?",
        "PR Title",
        "PR body",
        true,
        99L,
        1000L,
        true,
        hunk);
  }

  @Test
  void aReplyOnAThreadOfAWithheldFileIsSentNoneOfItsLines() {
    // #1959: GitHub sends the lines around the comment with it, and those are the file's content.
    authorize();
    var credentials = new CredentialFiles(1959);
    var hunk = "@@ -0,0 +1,4 @@\n+" + credentials.content(CredentialFiles.ENV).replace("\n", "\n+");

    serviceWith(CredentialFiles.formatter()).handle(replyOnThreadOf(CredentialFiles.ENV, hunk));

    var codeContext = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), any(), codeContext.capture(), any());
    assertEquals("", PromptTemplateEscaper.unfence(codeContext.getValue()).strip());
    credentials.assertNoneSentTo(replyAssistant);
  }

  @Test
  void aReplyOnAThreadOfAFileTheRepositoryAddedToTheListIsSentNoneOfItsLines() {
    authorize();
    when(repoSettingsResolver.resolve(any(), any(), any(), anyLong()))
        .thenReturn(
            new RepoSettings(
                List.of(), List.of(), "", null, "x.yml", "", List.of("config/secrets.yml")));

    serviceWith(CredentialFiles.formatter())
        .handle(replyOnThreadOf("config/secrets.yml", "@@ -1 +1 @@\n+token: first-value"));

    var codeContext = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), any(), codeContext.capture(), any());
    assertFalse(codeContext.getValue().contains("first-value"), codeContext.getValue());
  }

  @Test
  void aReplyOnAThreadOfAnyOtherFileKeepsItsHunk() {
    authorize();

    serviceWith(CredentialFiles.formatter())
        .handle(replyOnThreadOf("src/Foo.java", "@@ -1 +1 @@\n+int port = 8080;"));

    var codeContext = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), any(), codeContext.capture(), any());
    assertTrue(codeContext.getValue().contains("int port = 8080;"), codeContext.getValue());
  }

  @Test
  void aReplyWithNoHunkSendsNoCodeContext() {
    authorize();

    serviceWith(CredentialFiles.formatter()).handle(replyOnThreadOf("src/Foo.java", null));
    serviceWith(CredentialFiles.formatter()).handle(replyOnThreadOf("src/Foo.java", ""));

    var codeContext = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant, times(2)).reply(any(), any(), any(), codeContext.capture(), any());
    for (var sent : codeContext.getAllValues()) {
      assertEquals("", PromptTemplateEscaper.unfence(sent).strip());
    }
  }

  @Test
  void aThreadWhosePullRequestCannotBeListedIsTreatedAsOneOnAWithheldFile() {
    authorize();
    when(prClient.getPullRequestFiles(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenThrow(new IllegalStateException("github down"));

    serviceWith(CredentialFiles.formatter())
        .handle(replyOnThreadOf("settings.conf", "@@ -1 +1 @@\n+API_TOKEN=first-value"));

    var codeContext = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), any(), codeContext.capture(), any());
    assertFalse(codeContext.getValue().contains("first-value"), codeContext.getValue());
  }

  @Test
  void aReplyWhoseThreadFileIsNotKnownIsSentNoHunk() {
    authorize();
    var task = replyOnThreadOf(null, "@@ -1 +1 @@\n+API_TOKEN=first-value");

    serviceWith(CredentialFiles.formatter()).handle(task);

    var codeContext = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), any(), codeContext.capture(), any());
    assertFalse(codeContext.getValue().contains("first-value"), codeContext.getValue());
  }

  @Test
  void aMentionIsAnsweredFromADiffWithoutTheContentOfWithheldFiles() {
    authorize();
    var credentials = new CredentialFiles(1959);
    when(prClient.getPullRequestFiles(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of(credentials.with(fileDiff("src/Foo.java", "@@ -1 +1 @@\n+x", 1))));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("An answer."));

    serviceWith(CredentialFiles.formatter()).handle(mentionTask());

    var codeContext = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), any(), codeContext.capture(), any());
    assertTrue(
        codeContext.getValue().contains("### .netrc (added, +1 -0)\n" + WithheldFiles.SECTION_NOTE),
        codeContext.getValue());
    credentials.assertNoneSentTo(replyAssistant);
  }

  @Test
  void aReplyOnAThreadOfARenamedWithheldFileIsSentNoneOfItsLines() {
    authorize();
    when(prClient.getPullRequestFiles(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(
                GitHubPullRequestClient.FileDiff.builder("settings.conf")
                    .status("renamed")
                    .previousFilename(".env")
                    .additions(1)
                    .patch("@@ -1 +1,2 @@\n KEEP=1\n+API_TOKEN=first-value")
                    .build()));

    serviceWith(CredentialFiles.formatter())
        .handle(replyOnThreadOf("settings.conf", "@@ -1 +1,2 @@\n+API_TOKEN=first-value"));

    var codeContext = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), any(), codeContext.capture(), any());
    assertFalse(codeContext.getValue().contains("first-value"), codeContext.getValue());
  }

  @Test
  void withNothingWithheldAHunkIsSentWhateverIsKnownOfItsFile() {
    authorize();

    serviceWith(new ReviewDiffFormatter(List.of(), 5000))
        .handle(replyOnThreadOf(null, "@@ -1 +1 @@\n+int port = 8080;"));

    var codeContext = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), any(), codeContext.capture(), any());
    assertTrue(codeContext.getValue().contains("int port = 8080;"), codeContext.getValue());
    verify(prClient, never()).getPullRequestFiles(any(), any(), any(), any(), anyInt());
  }

  @Test
  void theBotsOwnCommentsOnAThreadOfAWithheldFileAreSentWithoutTheirText() {
    // #1959: a comment posted before the file was on the list can quote its lines.
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(
                GitHubReviewClient.PullRequestComment.builder(99L)
                    .path(".env")
                    .body("**HIGH — Token committed**\n\n`API_TOKEN=first-value` is a token.")
                    .user(new GitHubReviewClient.ReviewResponse.User(BOT))
                    .build(),
                GitHubReviewClient.PullRequestComment.builder(500L)
                    .inReplyToId(99L)
                    .path(".env")
                    .body("As the hunk shows, API_TOKEN=first-value.")
                    .user(new GitHubReviewClient.ReviewResponse.User(BOT))
                    .build(),
                GitHubReviewClient.PullRequestComment.builder(501L)
                    .inReplyToId(99L)
                    .path(".env")
                    .body("It is a test value.")
                    .user(new GitHubReviewClient.ReviewResponse.User("maintainer"))
                    .build()));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("An answer."));

    serviceWith(CredentialFiles.formatter()).handle(reviewThreadTask(true));

    var finding = ArgumentCaptor.forClass(String.class);
    var thread = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), finding.capture(), any(), thread.capture());
    assertFalse(finding.getValue().contains("first-value"), finding.getValue());
    assertTrue(finding.getValue().contains(WithheldFiles.UNNAMED_FINDING), finding.getValue());
    assertFalse(thread.getValue().contains("first-value"), thread.getValue());
    assertTrue(thread.getValue().contains("It is a test value."), thread.getValue());
  }

  @Test
  void aFindingAMentionNamesOnAWithheldFileIsListedWithoutAModelsTitle() {
    var rows =
        List.of(
            storedFinding(".env", 3, "Token API_TOKEN=first-value committed", "open"),
            storedFinding("src/A.java", 10, "SQL injection", "open"));
    var question =
        "@thrillhousebot what about .env:3 — Token API_TOKEN=first-value committed"
            + " and src/A.java:10 — SQL injection?";

    var named =
        DirectiveFeedback.openNamedIn(question, BotIdentity.from(null), rows, ".env"::equals);

    assertFalse(named.contains("first-value"), named);
    assertTrue(named.contains(".env:3 — " + WithheldFiles.UNNAMED_FINDING), named);
    assertTrue(named.contains("src/A.java:10 — SQL injection"), named);
  }

  @Test
  void aRepositorysListKeptFromAnEarlierReadStillAppliesToAReplyWhenItsConfigCannotBeRead() {
    authorize();
    when(repoSettingsResolver.resolve(any(), any(), any(), anyLong()))
        .thenThrow(new IllegalStateException("config down"));
    when(repoSettingsResolver.afterFailedRead("owner", "repo", 12345L))
        .thenReturn(RepoSettings.EMPTY.withWithheldFiles(List.of("config/**"), false));

    serviceWith(CredentialFiles.formatter())
        .handle(replyOnThreadOf("config/secrets.yml", "@@ -1 +1 @@\n+token: first-value"));

    var codeContext = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), any(), codeContext.capture(), any());
    assertFalse(codeContext.getValue().contains("first-value"), codeContext.getValue());
  }

  @Test
  void aMentionOnAThreadWhoseRootIsNotFoundIsSentNoHunkWhileAListIsInForce() {
    authorize();
    when(reviewClient.listPullRequestComments(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(List.of());
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("An answer."));

    serviceWith(CredentialFiles.formatter()).handle(reviewThreadTask(true));

    var codeContext = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), any(), codeContext.capture(), any());
    assertFalse(codeContext.getValue().contains("@@ -1 +1 @@"), codeContext.getValue());
  }

  @Test
  void aFindingAMentionNamesOnTheNewNameOfARenamedWithheldFileLosesItsTitleToo() {
    authorize();
    var title = "Token API_TOKEN=first-value committed";
    var row = storedFinding("settings.conf", 3, title, "open");
    var listed = storedFinding(".npmrc", 1, "Registry token " + title, "open");
    when(findingStates.load(new RepoScope(12345L, 67890L), 42))
        .thenReturn(Map.of(row.key(), row, listed.key(), listed));
    when(prClient.getPullRequestFiles(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenReturn(
            List.of(
                GitHubPullRequestClient.FileDiff.builder("settings.conf")
                    .status("renamed")
                    .previousFilename(".env")
                    .additions(1)
                    .patch("@@ -1 +1,2 @@\n KEEP=1\n+API_TOKEN=first-value")
                    .build()));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("An answer."));

    serviceWith(CredentialFiles.formatter())
        .handle(
            mentionTask(
                "@thrillhousebot what about settings.conf:3 — "
                    + title
                    + " and .npmrc:1 — Registry token "
                    + title
                    + "?"));

    var finding = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), finding.capture(), any(), any());
    assertTrue(
        finding.getValue().contains("settings.conf:3 — " + WithheldFiles.UNNAMED_FINDING),
        finding.getValue());
    assertTrue(
        finding.getValue().contains(".npmrc:1 — " + WithheldFiles.UNNAMED_FINDING),
        finding.getValue());
  }

  @Test
  void whenAMentionsFilesCannotBeListedEveryNamedFindingLosesAModelsTitle() {
    authorize();
    var row = storedFinding("src/A.java", 10, "SQL injection", "open");
    when(findingStates.load(new RepoScope(12345L, 67890L), 42)).thenReturn(Map.of(row.key(), row));
    when(prClient.getPullRequestFiles(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenThrow(new IllegalStateException("github down"));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("An answer."));

    serviceWith(CredentialFiles.formatter())
        .handle(mentionTask("@thrillhousebot what about src/A.java:10 — SQL injection?"));

    var finding = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), finding.capture(), any(), any());
    assertTrue(
        finding.getValue().contains("src/A.java:10 — " + WithheldFiles.UNNAMED_FINDING),
        finding.getValue());
  }

  @Test
  void withNoListAMentionsNamedFindingKeepsItsTitleWhenTheFilesCannotBeListed() {
    authorize();
    var row = storedFinding("src/A.java", 10, "SQL injection", "open");
    when(findingStates.load(new RepoScope(12345L, 67890L), 42)).thenReturn(Map.of(row.key(), row));
    when(prClient.getPullRequestFiles(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenThrow(new IllegalStateException("github down"));
    when(replyAssistant.reply(any(), any(), any(), any(), any())).thenReturn(aiOk("An answer."));

    serviceWith(new ReviewDiffFormatter(List.of(), 5000))
        .handle(mentionTask("@thrillhousebot what about src/A.java:10 — SQL injection?"));

    var finding = ArgumentCaptor.forClass(String.class);
    verify(replyAssistant).reply(any(), any(), finding.capture(), any(), any());
    assertTrue(finding.getValue().contains("src/A.java:10 — SQL injection"), finding.getValue());
  }

  @Test
  void aReplyWrittenWithoutTheThreadsCodeBecauseTheListingFailedSaysSo() {
    authorize();
    when(prClient.getPullRequestFiles(eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42)))
        .thenThrow(new IllegalStateException("github down"));

    serviceWith(CredentialFiles.formatter())
        .handle(replyOnThreadOf("src/Foo.java", "@@ -1 +1 @@\n+int port = 8080;"));

    var reply = ArgumentCaptor.forClass(GitHubReviewClient.ReplyToReviewCommentRequest.class);
    verify(reviewClient)
        .replyToReviewComment(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), eq(99L), reply.capture());
    assertEquals(
        "An answer." + MaintainerReplyService.FILES_NOT_LISTED_NOTE, reply.getValue().body());
  }

  @Test
  void aReplyOnAWithheldFileSaysNothingOfAListing() {
    authorize();

    serviceWith(CredentialFiles.formatter())
        .handle(replyOnThreadOf(".env", "@@ -1 +1 @@\n+API_TOKEN=first-value"));

    var reply = ArgumentCaptor.forClass(GitHubReviewClient.ReplyToReviewCommentRequest.class);
    verify(reviewClient)
        .replyToReviewComment(
            eq(AUTH), anyString(), eq("owner"), eq("repo"), eq(42), eq(99L), reply.capture());
    assertEquals("An answer.", reply.getValue().body());
  }
}
