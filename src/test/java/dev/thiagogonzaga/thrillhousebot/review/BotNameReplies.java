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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.ActiveModelSettings;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGitDataClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLException;
import dev.thiagogonzaga.thrillhousebot.github.GitHubLabelClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubTokenReads;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.ProjectStackResolver;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettingsResolver;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.notification.FailureCategory;
import dev.thiagogonzaga.thrillhousebot.notification.NotificationFormat;
import dev.thiagogonzaga.thrillhousebot.notification.NotificationPayloads;
import dev.thiagogonzaga.thrillhousebot.notification.ReviewOutcome;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiResponses.ModelLane;
import dev.thiagogonzaga.thrillhousebot.review.ai.DocGenerationParser;
import dev.thiagogonzaga.thrillhousebot.review.ai.DocGenerator;
import dev.thiagogonzaga.thrillhousebot.review.ai.FixGenerator;
import dev.thiagogonzaga.thrillhousebot.review.ai.FixResponseParser;
import dev.thiagogonzaga.thrillhousebot.review.ai.ImprovementParser;
import dev.thiagogonzaga.thrillhousebot.review.ai.PrDescribeAssistant;
import dev.thiagogonzaga.thrillhousebot.review.ai.PrImproveAssistant;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.review.ai.TruncationReport;
import dev.thiagogonzaga.thrillhousebot.webhook.CommentCommand;
import dev.thiagogonzaga.thrillhousebot.webhook.CommentCommandService;
import dev.thiagogonzaga.thrillhousebot.webhook.LearningCommands;
import dev.thiagogonzaga.thrillhousebot.webhook.ManualReviewAuthorizer;
import dev.thiagogonzaga.thrillhousebot.webhook.PrPauseService;
import dev.thiagogonzaga.thrillhousebot.webhook.TriggerDetector;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import org.mockito.ArgumentCaptor;

/**
 * The replies, notes and notices the census of {@link BotNameSpellingTest} and {@link
 * BotNameEscapingTest} read beside the summary comments, each written for one installation: posted
 * through the code that posts it where a mock can lead it there, else returned by the method that
 * writes it.
 */
final class BotNameReplies {

  private static final String OWNER = "o";

  private static final String REPO = "r";

  private static final int PR = 1;

  private static final String FILE = "src/A.java";

  private static final String PATCH = "@@ -1,3 +1,3 @@\n-old\n+new\n";

  private static final String UNRESOLVABLE_LINE =
      "{\"message\":\"Validation Failed\",\"errors\":[{\"resource\":\"PullRequestReviewComment\","
          + "\"code\":\"custom\",\"field\":\"pull_request_review_thread.line\","
          + "\"message\":\"could not be resolved\"}]}";

  private static final Finding KEY_FINDING =
      new Finding(RiskLevel.HIGH, Confidence.HIGH, FILE, 2, "Unchecked cast", "d", null, null);

  private static final Finding DOUBTFUL_FINDING =
      new Finding(RiskLevel.MEDIUM, Confidence.LOW, FILE, 3, "Check me", "d", null, null);

  private static final List<ReviewResponse.Finding> EARLIER =
      List.of(
          ReviewResponse.Finding.builder()
              .risk("high")
              .confidence("high")
              .file(FILE)
              .line(5)
              .title("Old leak")
              .description("d")
              .build());

  private static final ReviewLearningService.LearningView LEARNING =
      new ReviewLearningService.LearningView(
          1L,
          "convention",
          "",
          "",
          FILE,
          "Prefer records.",
          PR,
          "https://github.com/o/r/pull/1",
          "octocat",
          Instant.EPOCH,
          true,
          null,
          null);

  private BotNameReplies() {}

  /**
   * What the command service posts for {@code /help}, {@code /pause}, {@code /resume} twice (not
   * paused, then paused), {@code /resolve} with nothing to resolve, {@code /summary} over a
   * summary, {@code /describe} with no output, {@code /fix} as a pull request comment, {@code
   * /add-docs} switched off, and the paused notice.
   */
  static String commandReplies(BotIdentity identity) {
    var commands = Commands.of(identity);
    when(commands.pause().resume(any(), any(), any(), anyInt())).thenReturn(false, true);
    when(commands.loader().botSummaryCommentExists(any(), any(), any(), anyInt())).thenReturn(true);
    for (var command :
        List.of(
            CommentCommand.HELP,
            CommentCommand.PAUSE,
            CommentCommand.RESUME,
            CommentCommand.RESUME,
            CommentCommand.RESOLVE,
            CommentCommand.SUMMARY,
            CommentCommand.DESCRIBE,
            CommentCommand.FIX,
            CommentCommand.ADD_DOCS)) {
      commands.service().handle(context(command));
    }
    commands.service().notifyPaused(context(CommentCommand.REVIEW));
    return posted(commands.comments());
  }

  /** What each command that checks the pause posts on a paused pull request. */
  static String pausedReplies(BotIdentity identity) {
    var commands = Commands.of(identity);
    when(commands.pause().isPaused(any(), any(), any(), anyInt())).thenReturn(true);
    when(commands.config().review().addDocsEnabled()).thenReturn(true);
    when(commands.config().review().improveEnabled()).thenReturn(true);
    when(commands.config().review().generateTestsEnabled()).thenReturn(true);
    for (var command :
        List.of(
            CommentCommand.SUMMARY,
            CommentCommand.DESCRIBE,
            CommentCommand.CHANGELOG,
            CommentCommand.ADD_DOCS,
            CommentCommand.IMPROVE,
            CommentCommand.GENERATE_TESTS,
            CommentCommand.FIX)) {
      commands.service().handle(context(command));
    }
    return posted(commands.comments());
  }

  /**
   * What {@code /resolve} posts when GitHub leaves one of the bot's threads open, then when it
   * refuses one for want of the permission after resolving another.
   */
  static String resolveReplies(BotIdentity identity) {
    var commands = Commands.of(identity);
    var login = identity.logins().iterator().next();
    when(commands.reviews().listPullRequestComments(any(), any(), eq(OWNER), eq(REPO), eq(PR)))
        .thenReturn(List.of(threadRoot(1L, login), threadRoot(2L, login)));
    when(commands.threads().threadsByRootComment(any(), eq(OWNER), eq(REPO), eq(PR)))
        .thenReturn(
            Map.of(
                1L, new ReviewThreadService.ThreadRef("T1", false),
                2L, new ReviewThreadService.ThreadRef("T2", false)));
    when(commands.threads().resolve(any(), eq("T1"))).thenReturn(true);
    var refusal = TestMappers.strict().createArrayNode();
    refusal.addObject().put("message", "Resource not accessible by integration");
    when(commands.threads().resolve(any(), eq("T2")))
        .thenReturn(false)
        .thenThrow(GitHubGraphQLException.from(refusal));
    commands.service().handle(context(CommentCommand.RESOLVE));
    commands.service().handle(context(CommentCommand.RESOLVE));
    return posted(commands.comments());
  }

  /** {@code /learnings} on a repository with no learning, then with one. */
  static String learnings(BotIdentity identity) {
    var store = mock(ReviewLearnings.class);
    when(store.list(any())).thenReturn(List.of(), List.of(LEARNING));
    when(store.maxPerRepo()).thenReturn(50);
    var commands = new LearningCommands(store, identity, mock(ThrillhouseConfig.class));
    var listing = context(CommentCommand.LEARNINGS);
    return commands.reply(listing) + "\n\n" + commands.reply(listing);
  }

  /**
   * The suggestion commands: what {@code /add-docs} and {@code /improve} post for a pull request
   * they cannot read, and a generator's heading, footer and the replies the generators write with
   * its name.
   */
  /** A formatter that renders nothing and withholds no file's content. */
  private static ReviewDiffFormatter withholdingNothing() {
    var formatter = mock(ReviewDiffFormatter.class);
    when(formatter.withheld(any())).thenReturn(WithheldFiles.Globs.NONE);
    return formatter;
  }

  static String generatorReplies(BotIdentity identity) {
    var comments = mock(GitHubCommentClient.class);
    new DocGenerationService(
            mock(GitHubAuthClient.class),
            mock(GitHubPullRequestClient.class),
            mock(GitHubReviewClient.class),
            comments,
            withholdingNothing(),
            mock(SuggestionFormatter.class),
            mock(InstructionsResolver.class),
            mock(ProjectStackResolver.class),
            mock(DocGenerator.class),
            mock(DocGenerationParser.class),
            mock(RepoSettingsResolver.class),
            mock(DiffBudgetPlanner.class),
            mock(ActiveModelSettings.class),
            mock(ThrillhouseConfig.class),
            mock(ReviewTokenLedger.class),
            identity)
        .handle(new DocGenerationService.DocTask(OWNER, REPO, PR, "main", 1L));
    new PrImprovementService(
            mock(GitHubPullRequestClient.class),
            mock(GitHubReviewClient.class),
            comments,
            withholdingNothing(),
            mock(SuggestionFormatter.class),
            mock(InstructionsResolver.class),
            mock(PrImproveAssistant.class),
            mock(ImprovementParser.class),
            mock(RepoSettingsResolver.class),
            mock(DiffBudgetPlanner.class),
            mock(ActiveModelSettings.class),
            mock(ThrillhouseConfig.class),
            mock(ReviewTokenLedger.class),
            identity)
        .handle(new PrImprovementService.ImproveTask(OWNER, REPO, PR, "main", 1L), "auth");
    var generator =
        new PrDescriptionGenerator(
            mock(GitHubPullRequestClient.class),
            withholdingNothing(),
            mock(InstructionsResolver.class),
            mock(RepoSettingsResolver.class),
            mock(DiffBudgetPlanner.class),
            mock(ActiveModelSettings.class),
            mock(ThrillhouseConfig.class),
            mock(PrDescribeAssistant.class),
            mock(ReviewTokenLedger.class),
            identity);
    var name = generator.botDisplayName();
    return String.join(
        "\n\n",
        posted(comments),
        generator.commentHeader("— suggested title & description")
            + generator.commentFooter("*Suggestion only.*"),
        PrDescriptionGenerator.notCovered(name),
        ChangelogEntryGenerator.notCovered(name),
        UnitTestGenerator.nothingToTest(name),
        UnitTestGenerator.notCovered(name),
        DocGenerationService.couldNotPlace(name),
        PrImprovementService.nothingToImprove(name));
  }

  /**
   * The {@code /fix} replies on a thread that cannot be read, on a thread the bot did not open, on
   * a pull request that cannot be read, on one from a fork, after a failure no step answers for,
   * and with the command switched off.
   */
  static String fixReplies(BotIdentity identity) {
    var reviews = mock(GitHubReviewClient.class);
    var pulls = mock(GitHubPullRequestClient.class);
    var diffs = mock(ReviewDiffFormatter.class);
    when(diffs.withheld(any())).thenReturn(WithheldFiles.Globs.NONE);
    var fix =
        new FixService(
            inline(),
            mock(GitHubAuthClient.class),
            pulls,
            reviews,
            mock(GitHubGitDataClient.class),
            diffs,
            mock(InstructionsResolver.class),
            mock(RepoSettingsResolver.class),
            mock(ProjectStackResolver.class),
            mock(FixGenerator.class),
            mock(FixResponseParser.class),
            mock(ThrillhouseConfig.class),
            mock(ActiveModelSettings.class),
            mock(ReviewTokenLedger.class),
            detector(identity),
            identity);
    var task = new FixService.FixTask(OWNER, REPO, PR, "main", 1L, "octocat", 7L, FILE);
    fix.execute(task);
    when(reviews.getPullRequestComment(any(), any(), any(), any(), anyLong()))
        .thenReturn(threadRoot(7L, "octocat"), threadRoot(7L, identity.logins().iterator().next()));
    fix.execute(task);
    when(pulls.getPullRequest(any(), any(), eq(OWNER), eq(REPO), eq(PR)))
        .thenReturn(null, pullRequest("someone/" + REPO), pullRequest(OWNER + "/" + REPO));
    fix.execute(task);
    fix.execute(task);
    when(diffs.reviewableFiles(any())).thenThrow(new IllegalStateException("unreadable diff"));
    fix.execute(task);
    fix.declineDisabled(task);
    var replies = ArgumentCaptor.forClass(GitHubReviewClient.ReplyToReviewCommentRequest.class);
    verify(reviews, atLeastOnce())
        .replyToReviewComment(any(), any(), eq(OWNER), eq(REPO), eq(PR), eq(7L), replies.capture());
    return String.join(
        "\n\n",
        replies.getAllValues().stream()
            .map(GitHubReviewClient.ReplyToReviewCommentRequest::body)
            .toList());
  }

  /**
   * The acknowledgements of a maintainer's clear and decline directives, the reply on a thread a
   * maintainer cleared, the status notes a later round reads, and the note on a finding kept open
   * over a maintainer's reply.
   */
  static String maintainerReplies(BotIdentity identity) {
    return String.join(
        "\n\n",
        MaintainerReplyService.threadClearedAck(identity),
        MaintainerReplyService.threadClearOtherFindingAck(identity),
        MaintainerReplyService.threadDeclineAck(identity),
        MaintainerReplyService.clearDirectiveNoLocatorAck(identity),
        MaintainerReplyService.clearDirectiveUnauthorizedAck(identity),
        MaintainerReplyService.declineDirectiveNoLocatorAck(identity),
        MaintainerReplyService.declineDirectiveUnauthorizedAck(identity),
        MaintainerReplyService.mixedDirectiveNoLocatorAck(identity),
        MaintainerReplyService.mixedDirectiveUnauthorizedAck(identity),
        DirectiveFeedback.unreadDirectiveAck(identity),
        ReviewPublisher.clearedThreadReply(identity),
        FollowUpAnalyzer.conversationClearedNote(identity),
        FollowUpAnalyzer.conversationDeclinedNote(identity),
        FollowUpAnalyzer.threadClearedNote(identity),
        RebuttalContradiction.unsettledReplyNote("the content check holds it", identity));
  }

  /**
   * The reasons beside the bot's approvals the publisher dismisses: one for a round that does not
   * approve, one for a push.
   */
  static String dismissalReasons(BotIdentity identity) {
    var reviews = mock(GitHubReviewClient.class);
    var publisher = publisher(identity, reviews, mock(GitHubCommentClient.class), 0);
    var login = identity.logins().iterator().next();
    publisher.postReview(request(heldOnCi(), List.of(approval(1L, "sha1", login))));
    publisher.withdrawApprovalsAfterPush(
        "auth", OWNER, REPO, PR, "sha3", List.of(approval(2L, "sha2", login)));
    var reasons = ArgumentCaptor.forClass(String.class);
    verify(reviews, atLeastOnce())
        .dismissReview(
            anyString(), anyString(), eq(OWNER), eq(REPO), eq(PR), anyLong(), reasons.capture());
    return String.join("\n\n", reasons.getAllValues());
  }

  /** The Slack and Discord messages for a completed and for a failed review. */
  static String chatHeadlines(BotIdentity identity) {
    var completed = ReviewOutcome.completed(OWNER, REPO, PR, "abcdef1", "Title", null, heldOnCi());
    var failed =
        ReviewOutcome.failed(OWNER, REPO, PR, "abcdef1", "Title", null, FailureCategory.AI_TIMEOUT);
    var messages = new ArrayList<String>();
    for (var format : List.of(NotificationFormat.SLACK, NotificationFormat.DISCORD)) {
      for (var outcome : List.of(completed, failed)) {
        messages.add(
            new String(
                NotificationPayloads.render(
                    outcome, format, false, Instant.EPOCH, "0.0.0", identity),
                StandardCharsets.UTF_8));
      }
    }
    return String.join("\n\n", messages);
  }

  /** The comment suggesting labels, and the description of a label the bot creates. */
  static String labels(BotIdentity identity) {
    var config = mock(ThrillhouseConfig.class, RETURNS_DEEP_STUBS);
    when(config.review().labels().enabled()).thenReturn(true);
    when(config.review().labels().maxLabels()).thenReturn(3);
    when(config.review().labels().blocked()).thenReturn(Optional.empty());
    var labelClient = mock(GitHubLabelClient.class);
    var comments = mock(GitHubCommentClient.class);
    var labeler =
        new PrLabeler(config, labelClient, mock(GitHubTokenReads.class), comments, identity);
    labeler.applyOrSuggest(
        new PrLabeler.LabelRequest(
            "t",
            OWNER,
            REPO,
            PR,
            true,
            List.of("bug"),
            List.of(new GitHubLabelClient.Label("bug", null, "ededed"))));
    when(config.review().labels().apply()).thenReturn(true);
    when(config.review().labels().allowCreate()).thenReturn(true);
    labeler.applyOrSuggest(
        new PrLabeler.LabelRequest("t", OWNER, REPO, PR, false, List.of("area/api"), List.of()));
    var created = ArgumentCaptor.forClass(GitHubLabelClient.CreateLabelRequest.class);
    verify(labelClient).createLabel(any(), any(), eq(OWNER), eq(REPO), created.capture());
    return posted(comments) + "\n\n" + created.getValue().description();
  }

  /** The comment a finding gets on its file when GitHub refuses its line. */
  static String fileLevelNote(BotIdentity identity) {
    var reviews = mock(GitHubReviewClient.class);
    when(reviews.createPullRequestComment(any(), any(), any(), any(), anyInt(), any()))
        .thenAnswer(
            call -> {
              if (call.getArgument(5, GitHubReviewClient.CreatePullRequestCommentRequest.class)
                      .line()
                  != null) {
                throw new WebApplicationException(
                    Response.status(422).entity(UNRESOLVABLE_LINE).build());
              }
              return new GitHubReviewClient.PullRequestCommentResponse(2L, "c", FILE, null);
            });
    publisher(identity, reviews, mock(GitHubCommentClient.class), 10)
        .postInlineComments(
            new InlineFindingThreads.CommentTarget(
                "auth", OWNER, REPO, PR, "sha", Optional.empty(), finding -> ""),
            result(List.of(KEY_FINDING), List.of(), List.of()),
            new DiffLineResolver(Map.of(FILE, PATCH)));
    var comments =
        ArgumentCaptor.forClass(GitHubReviewClient.CreatePullRequestCommentRequest.class);
    verify(reviews, atLeastOnce())
        .createPullRequestComment(any(), any(), any(), any(), eq(PR), comments.capture());
    return comments.getAllValues().getLast().body();
  }

  /**
   * Review bodies: a round whose findings got no thread over an earlier finding it closed, a round
   * with nothing new over one still open, a round held on a pending check, one held on a CI status
   * that could not be read, and a body GitHub refused posted as a comment.
   */
  static String reviewBodies(BotIdentity identity) {
    var reviews = mock(GitHubReviewClient.class);
    var comments = mock(GitHubCommentClient.class);
    var publisher = publisher(identity, reviews, comments, 0);
    var findings =
        result(
            List.of(KEY_FINDING, DOUBTFUL_FINDING),
            List.of(new ReviewResult.PreviousFindingStatus(1, "resolved", "fixed")),
            List.of());
    var stillOpen =
        result(
            List.of(),
            List.of(new ReviewResult.PreviousFindingStatus(1, "unresolved", "still there")),
            List.of(DOUBTFUL_FINDING));
    publisher.postReview(request(findings, List.of()));
    publisher.postReview(request(stillOpen, List.of()));
    publisher.postReview(request(heldOnCi(), List.of()));
    publisher.postReview(request(unreadableCi(), List.of()));
    when(reviews.createReview(anyString(), anyString(), anyString(), anyString(), anyInt(), any()))
        .thenThrow(new WebApplicationException(422));
    publisher.postReview(request(findings, List.of()));
    var bodies = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviews, atLeastOnce())
        .createReview(anyString(), anyString(), eq(OWNER), eq(REPO), eq(PR), bodies.capture());
    var all = new ArrayList<String>();
    bodies.getAllValues().forEach(review -> all.add(review.body()));
    all.add(posted(comments));
    return String.join("\n\n", all);
  }

  /**
   * The review bodies that list findings no thread holds: one GitHub accepted no thread for, and
   * one whose thread sat on a batched review GitHub did not submit.
   */
  static String listingBodies(BotIdentity identity) {
    var round = request(result(List.of(KEY_FINDING), List.of(), List.of()), List.of());
    var refused = mock(GitHubReviewClient.class);
    when(refused.createPullRequestComment(any(), any(), any(), any(), anyInt(), any()))
        .thenThrow(
            new WebApplicationException(Response.status(422).entity(UNRESOLVABLE_LINE).build()));
    publisher(identity, refused, mock(ReviewThreadService.class), publisherConfig(10))
        .postReview(round);
    var batched = mock(GitHubReviewClient.class);
    when(batched.createPendingReview(any(), any(), any(), any(), anyInt(), any()))
        .thenReturn(
            GitHubReviewClient.ReviewResponse.builder(9L)
                .body("")
                .state("PENDING")
                .commitId("sha2")
                .nodeId("PRR_9")
                .build());
    when(batched.submitReview(any(), any(), any(), any(), anyInt(), anyLong(), any()))
        .thenThrow(new WebApplicationException(422));
    var threads = mock(ReviewThreadService.class);
    when(threads.addPendingReviewThread(any(), any(), any(), anyInt(), any(), any()))
        .thenReturn("PRRT_1");
    var config = publisherConfig(10);
    when(config.review().batchedInlineReviewEnabled()).thenReturn(true);
    publisher(identity, batched, threads, config).postReview(round);
    return reviewBody(refused) + "\n\n" + reviewBody(batched);
  }

  /**
   * The failure notices of a review whose answer was cut on a length limit and of one the provider
   * refused for exceeding the model's context window.
   */
  static String lengthFailureNotices(BotIdentity identity) {
    var comments = mock(GitHubCommentClient.class);
    var publisher = publisher(identity, mock(GitHubReviewClient.class), comments, 0);
    publisher.postTruncationFailureNotice(
        "auth",
        OWNER,
        REPO,
        PR,
        new TruncationReport(ModelLane.ACTIVE, null, null, null).failureExplanation());
    publisher.postContextWindowFailureNotice("auth", OWNER, REPO, PR);
    return posted(comments);
  }

  /** The body of the one review posted through {@code reviews}. */
  private static String reviewBody(GitHubReviewClient reviews) {
    var review = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviews).createReview(any(), any(), eq(OWNER), eq(REPO), eq(PR), review.capture());
    return review.getValue().body();
  }

  private static ReviewResult result(
      List<Finding> findings,
      List<ReviewResult.PreviousFindingStatus> statuses,
      List<Finding> openPrevious) {
    return ReviewResult.builder(
            findings,
            new ReviewResult.Verdict(
                findings.isEmpty() ? ReviewState.COMMENT : ReviewState.REQUEST_CHANGES,
                false,
                ReviewResult.CheckRunSettings.DEFAULT))
        .highCount(findings.isEmpty() ? 0 : 1)
        .mediumCount(findings.isEmpty() ? 0 : 1)
        .highestRisk(findings.isEmpty() ? null : RiskLevel.HIGH)
        .previousStatuses(statuses)
        .openPreviousFindings(openPrevious)
        .build();
  }

  /** A round with no finding whose approval a pending check holds back. */
  private static ReviewResult heldOnCi() {
    return ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
        .offendingCiChecks(List.of(new ReviewResult.CiCheck("build", "check-run", "pending", null)))
        .build();
  }

  /** A round with no finding whose approval a CI status that could not be read holds back. */
  private static ReviewResult unreadableCi() {
    return ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
        .ciUnreadable(true)
        .build();
  }

  /** A thread's root comment by {@code login}, which names a finding. */
  private static GitHubReviewClient.PullRequestComment threadRoot(long id, String login) {
    return GitHubReviewClient.PullRequestComment.builder(id)
        .path(FILE)
        .body("**🔴 HIGH — Unchecked cast**\n\nThe cast can fail.")
        .user(new GitHubReviewClient.ReviewResponse.User(login))
        .build();
  }

  /** An open pull request whose head branch is in {@code headRepository}. */
  private static GitHubPullRequestClient.PullRequestDetails pullRequest(String headRepository) {
    return GitHubPullRequestClient.PullRequestDetails.builder()
        .title("Title")
        .body("Body")
        .head(
            new GitHubPullRequestClient.Ref(
                "sha2", "feature", new GitHubPullRequestClient.RefRepo(headRepository)))
        .base(new GitHubPullRequestClient.Ref("sha1", "main"))
        .build();
  }

  private static ReviewPublisher.PostReviewRequest request(
      ReviewResult result, List<GitHubReviewClient.ReviewResponse> priorReviews) {
    return ReviewPublisher.PostReviewRequest.builder(OWNER, REPO, PR)
        .auth("auth")
        .commitSha("sha2")
        .result(result)
        .lineResolver(new DiffLineResolver(Map.of(FILE, PATCH)))
        .previousFindings(EARLIER)
        .priorReviews(priorReviews)
        .build();
  }

  private static GitHubReviewClient.ReviewResponse approval(long id, String sha, String login) {
    return GitHubReviewClient.ReviewResponse.builder(id)
        .body("")
        .state("APPROVED")
        .commitId(sha)
        .user(new GitHubReviewClient.ReviewResponse.User(login))
        .build();
  }

  /** A publisher for {@code identity} that opens at most {@code maxComments} inline threads. */
  private static ReviewPublisher publisher(
      BotIdentity identity,
      GitHubReviewClient reviews,
      GitHubCommentClient comments,
      int maxComments) {
    return new ReviewPublisher(
        reviews,
        comments,
        mock(ReviewThreadService.class),
        new SuggestionFormatter(),
        mock(FollowUpAnalyzer.class),
        mock(PrLabeler.class),
        publisherConfig(maxComments),
        identity,
        new PendingReviewGuard(),
        new StrandedThreads(reviews, identity, new WithdrawalTiming()));
  }

  /** A publisher for {@code identity} on {@code config} that posts no conversation comment. */
  private static ReviewPublisher publisher(
      BotIdentity identity,
      GitHubReviewClient reviews,
      ReviewThreadService threads,
      ThrillhouseConfig config) {
    return new ReviewPublisher(
        reviews,
        mock(GitHubCommentClient.class),
        threads,
        new SuggestionFormatter(),
        mock(FollowUpAnalyzer.class),
        mock(PrLabeler.class),
        config,
        identity,
        new PendingReviewGuard(),
        new StrandedThreads(reviews, identity, new WithdrawalTiming()));
  }

  /** The configuration of a publisher that opens at most {@code maxComments} inline threads. */
  private static ThrillhouseConfig publisherConfig(int maxComments) {
    var config = mock(ThrillhouseConfig.class, RETURNS_DEEP_STUBS);
    when(config.github().writeRetryBudget()).thenReturn(Duration.ofMinutes(5));
    when(config.review().maxReviewComments()).thenReturn(maxComments);
    when(config.review().blockingStrictness()).thenReturn("balanced");
    return config;
  }

  /** The trigger detector of a deployment whose bot logins are {@code identity}'s. */
  private static TriggerDetector detector(BotIdentity identity) {
    var config = mock(ThrillhouseConfig.class, RETURNS_DEEP_STUBS);
    when(config.github().botLogins()).thenReturn(List.copyOf(identity.logins()));
    return new TriggerDetector(config);
  }

  /**
   * A command service of a deployment on {@code identity}'s logins, branded as shipped, where every
   * commenter may run a command, with the collaborators a render stubs.
   */
  private record Commands(
      CommentCommandService service,
      GitHubCommentClient comments,
      GitHubReviewClient reviews,
      ReviewThreadService threads,
      PrPauseService pause,
      ReviewContextLoader loader,
      ThrillhouseConfig config) {

    static Commands of(BotIdentity identity) {
      var comments = mock(GitHubCommentClient.class);
      var reviews = mock(GitHubReviewClient.class);
      var threads = mock(ReviewThreadService.class);
      var pause = mock(PrPauseService.class);
      var loader = mock(ReviewContextLoader.class);
      var auth = mock(GitHubAuthClient.class);
      when(auth.getAuthHeader(anyLong(), anyString())).thenReturn("token");
      var config = mock(ThrillhouseConfig.class, RETURNS_DEEP_STUBS);
      when(config.review().branding()).thenReturn(null);
      when(config.review().fix().enabled()).thenReturn(true);
      var authorizer = mock(ManualReviewAuthorizer.class);
      when(authorizer.isAuthorized(any(), any(), anyLong(), any(), any())).thenReturn(true);
      var service =
          new CommentCommandService(
              inline(),
              auth,
              comments,
              reviews,
              threads,
              mock(ReviewDispatcher.class),
              loader,
              pause,
              authorizer,
              detector(identity),
              mock(PrDescriptionGenerator.class),
              mock(ChangelogEntryGenerator.class),
              mock(DocGenerationService.class),
              mock(PrImprovementService.class),
              mock(UnitTestGenerator.class),
              config,
              mock(LearningCommands.class),
              identity);
      return new Commands(service, comments, reviews, threads, pause, loader, config);
    }
  }

  private static CommentCommandService.CommandContext context(CommentCommand command) {
    return new CommentCommandService.CommandContext(
        command, OWNER, REPO, PR, "main", 1L, 2L, "octocat", "OWNER");
  }

  /** An executor that runs what it is given on the calling thread. */
  private static ExecutorService inline() {
    var executor = mock(ExecutorService.class);
    doAnswer(
            call -> {
              call.getArgument(0, Runnable.class).run();
              return null;
            })
        .when(executor)
        .execute(any(Runnable.class));
    return executor;
  }

  /** Every conversation comment posted through {@code comments}, in order. */
  private static String posted(GitHubCommentClient comments) {
    var posted = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(comments, atLeastOnce())
        .createComment(any(), any(), eq(OWNER), eq(REPO), eq(PR), posted.capture());
    return String.join(
        "\n\n",
        posted.getAllValues().stream()
            .map(GitHubCommentClient.CreateCommentRequest::body)
            .toList());
  }
}
