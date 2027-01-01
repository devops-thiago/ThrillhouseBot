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

import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.LogSafe;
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
import dev.thiagogonzaga.thrillhousebot.review.ai.AiResponseTruncatedException;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiResponses;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReasoningRepeat;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReplyAssistant;
import dev.thiagogonzaga.thrillhousebot.review.ai.ResponseCaps;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.webhook.ManualReviewAuthorizer;
import dev.thiagogonzaga.thrillhousebot.webhook.TriggerDetector;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.control.ActivateRequestContext;
import jakarta.inject.Inject;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.eclipse.microprofile.rest.client.inject.RestClient;

/**
 * Answers a maintainer who replied to one of the bot's review findings, or who mentioned {@code
 * @thrillhousebot} in a PR thread, with a contextual AI reply.
 *
 * <p>Runs off the webhook ACK path (on the review executor): it loads the surrounding context,
 * builds a threaded prompt, calls the {@link ReplyAssistant}, and posts the answer back into the
 * same thread (for inline review comments) or as a PR comment (for top-level mentions). Every step
 * fails soft — a maintainer asking a question must never break, and a failure simply means no reply
 * is posted rather than a noisy error on the PR.
 */
@ApplicationScoped
public class MaintainerReplyService {

  private static final String ACCEPT = "application/vnd.github+json";

  private final GitHubAuthClient authClient;
  private final ManualReviewAuthorizer authorizer;
  private final TriggerDetector triggerDetector;
  private final GitHubReviewClient reviewClient;
  private final GitHubCommentClient commentClient;
  private final GitHubPullRequestClient prClient;
  private final ReviewDiffFormatter diffFormatter;
  private final ReplyAssistant replyAssistant;
  private final RepoSettingsResolver repoSettingsResolver;
  private final BotIdentity botIdentity;
  private final ResponseCaps responseCaps;
  private final ReviewThreadService reviewThreadService;
  private final ThrillhouseConfig config;
  private final ReviewTokenLedger tokenLedger;
  private final PendingReviewGuard pendingReviewGuard;
  private final FindingStates findingStates;

  @Inject
  public MaintainerReplyService(
      GitHubAuthClient authClient,
      ManualReviewAuthorizer authorizer,
      TriggerDetector triggerDetector,
      @RestClient GitHubReviewClient reviewClient,
      @RestClient GitHubCommentClient commentClient,
      GitHubPullRequestClient prClient,
      ReviewDiffFormatter diffFormatter,
      ReplyAssistant replyAssistant,
      RepoSettingsResolver repoSettingsResolver,
      BotIdentity botIdentity,
      ResponseCaps responseCaps,
      ReviewThreadService reviewThreadService,
      ThrillhouseConfig config,
      ReviewTokenLedger tokenLedger,
      PendingReviewGuard pendingReviewGuard,
      FindingStates findingStates) {
    this.authClient = authClient;
    this.authorizer = authorizer;
    this.triggerDetector = triggerDetector;
    this.reviewClient = reviewClient;
    this.commentClient = commentClient;
    this.prClient = prClient;
    this.diffFormatter = diffFormatter;
    this.replyAssistant = replyAssistant;
    this.repoSettingsResolver = repoSettingsResolver;
    this.botIdentity = botIdentity;
    this.responseCaps = responseCaps;
    this.reviewThreadService = reviewThreadService;
    this.config = config;
    this.tokenLedger = tokenLedger;
    this.pendingReviewGuard = pendingReviewGuard;
    this.findingStates = findingStates;
  }

  /**
   * Context for one conversational reply, captured from the webhook so the heavy work can run
   * asynchronously.
   *
   * @param owner repository owner login
   * @param repo repository name
   * @param prNumber pull request number
   * @param installationId GitHub App installation id
   * @param repositoryId GitHub repository id, scoping the stored findings with the installation
   * @param commenterLogin login of the maintainer who triggered the reply
   * @param authorAssociation the commenter's {@code author_association} (for cheap auth rejection)
   * @param question the maintainer's message the bot must answer
   * @param prTitle PR title (best-effort context)
   * @param prDescription PR body (best-effort context)
   * @param reviewThread {@code true} to answer inside an inline review thread, {@code false} to
   *     post a top-level PR comment for a mention
   * @param rootCommentId the review thread's root comment id (the inline comment to reply under);
   *     {@code null} for a top-level mention
   * @param triggeringCommentId id of the comment that triggered this reply, excluded from the
   *     rendered thread so the question is not shown twice
   * @param mentioned whether the maintainer explicitly {@code @}-mentioned the bot
   * @param diffHunk the inline comment's diff hunk (review-thread locality); {@code null} otherwise
   */
  public record ReplyTask(
      String owner,
      String repo,
      int prNumber,
      long installationId,
      long repositoryId,
      String commenterLogin,
      String authorAssociation,
      String question,
      String prTitle,
      String prDescription,
      boolean reviewThread,
      Long rootCommentId,
      long triggeringCommentId,
      boolean mentioned,
      String diffHunk) {}

  /** Builds and posts the reply. Swallows every failure after logging it. */
  @ActivateRequestContext
  public void handle(ReplyTask task) {
    try {
      if (!authorizer.isAuthorized(
          task.owner(),
          task.repo(),
          task.installationId(),
          task.commenterLogin(),
          task.authorAssociation())) {
        Log.infof(
            "Ignoring conversational reply request from @%s on %s/%s #%d — not authorized",
            task.commenterLogin(), task.owner(), task.repo(), task.prNumber());
        return;
      }
      var auth = authClient.getAuthHeader(task.installationId(), task.repo());
      if (task.reviewThread()) {
        handleReviewThreadReply(auth, task);
      } else {
        handleMention(auth, task);
      }
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Failed to post conversational reply on %s/%s #%d",
          task.owner(),
          task.repo(),
          task.prNumber());
    }
  }

  private void handleReviewThreadReply(String auth, ReplyTask task) {
    var comments = listReviewComments(auth, task);
    var root = findRoot(comments, task.rootCommentId());
    boolean rootIsBot = root != null && isFromBot(root);
    if (!task.mentioned() && !rootIsBot) {
      Log.debugf(
          "Skipping review-thread reply on %s/%s #%d — not a bot thread and no mention",
          task.owner(), task.repo(), task.prNumber());
      return;
    }
    if (task.rootCommentId() == null) {
      Log.debugf("Skipping review-thread reply with no resolvable root comment");
      return;
    }

    if (FollowUpAnalyzer.isClearDirective(task.question(), botIdentity)) {
      clearFromThread(auth, task, rootIsBot ? root : null, comments);
      return;
    }
    if (FollowUpAnalyzer.isDeclineDirective(task.question(), botIdentity)) {
      acknowledgeThreadDecline(auth, task, root, comments);
      return;
    }

    // #1959: of a thread on a file whose content is withheld, the model gets no line of the file:
    // not the hunk, and not what the bot wrote there, which may quote it.
    var threadFile = threadFile(auth, task, root);
    boolean withheld = threadFile != ThreadFile.SENT;
    String finding = rootIsBot ? ownComment(root.body(), withheld) : "";
    String thread = renderThread(threadFor(comments, withheld), task);

    String reply =
        generateReply(
            task.question(),
            PromptSections.prContext(task.prTitle(), task.prDescription()),
            finding,
            withheld || task.diffHunk() == null ? "" : task.diffHunk(),
            thread,
            root != null && root.path() != null ? Set.of(root.path()) : Set.of());
    if (reply == null) {
      return;
    }
    replyInThread(
        auth, task, threadFile == ThreadFile.NOT_LISTED ? reply + FILES_NOT_LISTED_NOTE : reply);
    Log.infof(
        "Posted conversational reply in review thread %d on %s/%s #%d",
        task.rootCommentId(), task.owner(), task.repo(), task.prNumber());
  }

  /**
   * Applies an {@code @thrillhousebot resolved} directive a maintainer replied on a review thread
   * (#1066): it closes the finding that thread belongs to, so the thread is resolved here and the
   * reply is a deterministic acknowledgement, never a generated answer that could claim a
   * resolution that did not happen. The review applies the same directive to the finding's status
   * ({@code FollowUpAnalyzer.clearNamedInConversation}), by the same two rules: an author with
   * confirmed write access, and a naming that names no other finding ({@link
   * FollowUpAnalyzer#threadDirectiveNamesItsFinding}).
   *
   * @param botRoot the thread's root comment when it is the bot's, else {@code null}
   * @param comments the pull request's review comments
   */
  private void clearFromThread(
      String auth,
      ReplyTask task,
      GitHubReviewClient.PullRequestComment botRoot,
      List<GitHubReviewClient.PullRequestComment> comments) {
    String ack;
    if (!holdsWriteAccess(task)) {
      ack = clearDirectiveUnauthorizedAck(botIdentity);
    } else if (botRoot == null) {
      ack = THREAD_CLEAR_NOT_A_FINDING_ACK;
    } else if (!FollowUpAnalyzer.threadDirectiveNamesItsFinding(
        task.question(), botRoot.path(), FollowUpAnalyzer.threadLines(botRoot))) {
      ack = threadClearOtherFindingAck(botIdentity);
    } else {
      ack = resolveAndAcknowledge(auth, task, newestThreadKey(botRoot, comments));
    }
    replyInThread(auth, task, ack);
    Log.infof(
        "Acknowledged a maintainer clear directive in review thread %d on %s/%s #%d",
        task.rootCommentId(), task.owner(), task.repo(), task.prNumber());
  }

  /**
   * Answers an {@code @thrillhousebot declined} directive a maintainer replied on a review thread
   * with fixed text (#1710): a generated answer could claim the finding was closed. The reply does
   * not settle the finding's status by itself: the next review weighs it as the maintainer's answer
   * ({@link FollowUpAnalyzer#recheckDeclines}). The directive itself counts on a thread in one
   * place, when a review decides whether a repeat of the finding is posted ({@code
   * FollowUpAnalyzer.declinedOnOwnThread}, #1890).
   *
   * @param root the thread's root comment, or {@code null} when it could not be read
   * @param comments the pull request's review comments
   */
  private void acknowledgeThreadDecline(
      String auth,
      ReplyTask task,
      GitHubReviewClient.PullRequestComment root,
      List<GitHubReviewClient.PullRequestComment> comments) {
    replyInThread(auth, task, threadDeclineAnswer(task, root, comments));
    Log.infof(
        "Acknowledged a maintainer decline directive in review thread %d on %s/%s #%d",
        task.rootCommentId(), task.owner(), task.repo(), task.prNumber());
  }

  private String threadDeclineAnswer(
      ReplyTask task,
      GitHubReviewClient.PullRequestComment root,
      List<GitHubReviewClient.PullRequestComment> comments) {
    if (!holdsWriteAccess(task)) {
      return declineDirectiveUnauthorizedAck(botIdentity);
    }
    // A root that was not read may be a finding's, so nothing is said against it.
    if (root != null && !(isFromBot(root) && carriesFindingMarker(root))) {
      return THREAD_DECLINE_NOT_A_FINDING_ACK;
    }
    if (root != null && hasNewerThread(root, comments)) {
      return THREAD_DECLINE_RAISED_AGAIN_ACK;
    }
    return threadDeclineAck(botIdentity);
  }

  private boolean isFromBot(GitHubReviewClient.PullRequestComment comment) {
    return comment.user() != null && triggerDetector.isBotComment(comment.user().login());
  }

  /**
   * Whether the bot's comment {@code root} opens a finding's thread. Every finding is posted with
   * its marker; a suggestion of {@code /improve} or {@code /add-docs} has none, and no review reads
   * the replies to it.
   */
  private static boolean carriesFindingMarker(GitHubReviewClient.PullRequestComment root) {
    return SuggestionFormatter.parseFindingMarker(root.body()).isPresent();
  }

  /**
   * Posts {@code body} in the task's review thread, once no batched review holds a pending review
   * on the pull request (#1434): GitHub keeps one pending review per user, so a reply posted inside
   * that window could join it unseen. A wait that runs out still replies.
   */
  private void replyInThread(String auth, ReplyTask task, String body) {
    if (!pendingReviewGuard.awaitNoPendingReview(task.owner(), task.repo(), task.prNumber())) {
      Log.warnf(
          "A review on %s/%s #%d still holds its pending review — replying in thread %d anyway",
          task.owner(), task.repo(), task.prNumber(), task.rootCommentId());
    }
    reviewClient.replyToReviewComment(
        auth,
        ACCEPT,
        task.owner(),
        task.repo(),
        task.prNumber(),
        task.rootCommentId(),
        new GitHubReviewClient.ReplyToReviewCommentRequest(body));
  }

  /**
   * Resolves the task's review thread and returns the acknowledgement for the outcome (already
   * resolved counts as resolved). Any failure reads as not resolved, so the acknowledgement never
   * claims a close GitHub did not confirm; a missing App permission is named (#1471). The stored
   * row of the finding under {@code key} is closed with its thread (#1437).
   */
  private String resolveAndAcknowledge(String auth, ReplyTask task, Optional<String> key) {
    try {
      var thread =
          reviewThreadService
              .threadsByRootComment(auth, task.owner(), task.repo(), task.prNumber())
              .get(task.rootCommentId());
      var closed =
          thread != null && (thread.resolved() || reviewThreadService.resolve(auth, thread.id()));
      if (!closed) {
        return THREAD_CLEAR_PENDING_ACK;
      }
      key.ifPresent(finding -> recordClose(task, finding));
      return threadClearedAck(botIdentity);
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Failed to resolve review thread %d on %s/%s #%d for a clear directive",
          task.rootCommentId(),
          task.owner(),
          task.repo(),
          task.prNumber());
      return e instanceof GitHubGraphQLException refusal && refusal.isNotPermitted()
          ? THREAD_CLEAR_NOT_PERMITTED_ACK
          : THREAD_CLEAR_PENDING_ACK;
    }
  }

  /**
   * The key of {@code root}'s finding when {@code root} is its newest thread, the one the next
   * review reads a clear on. A finding raised again has another, and a reply on the thread it left
   * behind does not close it.
   */
  private Optional<String> newestThreadKey(
      GitHubReviewClient.PullRequestComment root,
      List<GitHubReviewClient.PullRequestComment> comments) {
    return SuggestionFormatter.parseFindingKey(root.body())
        .filter(key -> !hasNewerThread(root, comments));
  }

  /** Whether {@code root}'s finding was raised again on a thread newer than {@code root}'s. */
  private boolean hasNewerThread(
      GitHubReviewClient.PullRequestComment root,
      List<GitHubReviewClient.PullRequestComment> comments) {
    var threads = FindingLedger.markedRoots(comments, botIdentity);
    return SuggestionFormatter.parseFindingKey(root.body()).stream()
        .flatMap(key -> threads.getOrDefault(key, List.of()).stream())
        .anyMatch(other -> other.id() > root.id());
  }

  /**
   * Closes the stored row of the finding whose thread this reply resolved. The next review applies
   * the same reply to the finding, so a write that fails here is made up for there and never costs
   * the acknowledgement.
   */
  private void recordClose(ReplyTask task, String key) {
    try {
      var recorded =
          findingStates.closeByReply(
              new RepoScope(task.installationId(), task.repositoryId()),
              task.owner() + "/" + task.repo(),
              task.prNumber(),
              key);
      Log.infof(
          "Resolved the thread of finding key %s on %s/%s #%d for a maintainer's reply; its stored"
              + " row was %s",
          key,
          task.owner(),
          task.repo(),
          task.prNumber(),
          recorded ? "closed" : "not open, or not there yet");
    } catch (RuntimeException e) {
      Log.warnf(
          "Resolved the thread of finding key %s on %s/%s #%d but could not close its stored row;"
              + " the next review does: %s",
          key, task.owner(), task.repo(), task.prNumber(), LogSafe.oneLine(e.toString()));
    }
  }

  /**
   * Acknowledgement for a clear directive replied on a finding's thread that this reply resolved.
   * The directive is rendered inside a code span, the form {@link
   * FollowUpAnalyzer#isClearDirective} treats as documentation, so the bot's own reply never reads
   * as a fresh directive.
   */
  static String threadClearedAck(BotIdentity botIdentity) {
    return "✅ Closed by a maintainer's `@"
        + botIdentity.primaryMention()
        + " resolved` reply on this thread — this finding is no longer tracked as open, and the"
        + " thread is resolved. Re-open it if that was not intended.";
  }

  /** Acknowledgement when the directive's naming is not this thread's finding's locator. */
  static String threadClearOtherFindingAck(BotIdentity botIdentity) {
    return "That reply names a `path:line` that is not this thread's finding, so nothing was closed"
        + " here. Reply on that finding's own thread, post the directive on the PR conversation,"
        + " or reply `@"
        + botIdentity.primaryMention()
        + " resolved` here with no locator to close this one.";
  }

  /** Acknowledgement when the directive is replied on a thread that is not one of the bot's. */
  static final String THREAD_CLEAR_NOT_A_FINDING_ACK =
      "This thread is not one of the review's findings, so there is nothing here to close.";

  /**
   * Acknowledgement when the thread could not be resolved now. It claims no close: the next review
   * reads the directive on the finding's own thread and closes the finding then.
   */
  static final String THREAD_CLEAR_PENDING_ACK =
      "This thread could not be resolved just now. The next review reads this reply and closes the"
          + " finding the thread belongs to.";

  /**
   * Acknowledgement when GitHub refused the resolve because the App lacks the permission. It keeps
   * the thread and the finding apart: the review applies the directive to the finding's status
   * without resolving anything on GitHub, so only the thread waits for the permission.
   */
  static final String THREAD_CLEAR_NOT_PERMITTED_ACK =
      "This thread stays open: GitHub does not let this App resolve review threads. Whoever runs"
          + " the bot needs to grant it "
          + ReviewThreadService.RESOLVE_PERMISSION
          + " and accept the change on the installation. The finding does not wait for that: the"
          + " next review reads this reply and stops tracking the finding as open.";

  /**
   * Acknowledgement for a decline directive replied on a finding's thread (#1710). It claims no
   * status, because the reply settles none by itself, and promises only what every review does: a
   * finding kept open stays in the summary's counts ({@link PrSummaryGenerator#currentState}; past
   * the Key Findings cap it is not named), while an older round's finding whose decline stands
   * leaves them without a word. That a review also reads the directive here to keep a repeat out
   * ({@code FollowUpAnalyzer.declinedOnOwnThread}) is left out of the text.
   */
  static String threadDeclineAck(BotIdentity botIdentity) {
    return "On a review thread, a decline does not settle the finding by itself. While the finding"
        + " is open, the next review weighs this reply as the maintainer's answer. If it keeps the"
        + " finding open, the summary still counts it. The next review applies a decline posted on"
        + " the pull request's conversation as `@"
        + botIdentity.primaryMention()
        + " declined <path>:<line> — <title>`, with the reason on the next line, unless the"
        + " reviewed code contradicts that reason.";
  }

  /** The decline counterpart of {@link #THREAD_CLEAR_NOT_A_FINDING_ACK}. */
  static final String THREAD_DECLINE_NOT_A_FINDING_ACK =
      "This thread is not one of the review's findings, so there is nothing here to decline.";

  /**
   * Acknowledgement when the thread's finding was raised again on a newer thread, the only one
   * whose replies decide the finding's status. The clear directive keeps to the same thread ({@link
   * #newestThreadKey}). The text does not call the older thread's replies ignored: once the finding
   * is closed, one of them still keeps a repeat out ({@link
   * FollowUpAnalyzer#dropRepliedDuplicates}).
   */
  static final String THREAD_DECLINE_RAISED_AGAIN_ACK =
      "This finding was raised again on a newer thread, and its status follows the replies"
          + " there. Post this reply on that thread instead.";

  /**
   * Acknowledgement posted for an {@code @thrillhousebot resolved} comment that names at least one
   * locator. Deliberately deterministic prose rather than an assistant answer: the directive is an
   * instruction the review path acts on, not a question, and a generated reply could contradict or
   * overstate what it does.
   *
   * <p>It states what will be <em>evaluated</em>, never that a clear happened. This reply is
   * written before any review has run — no prior round is loaded here and no findings exist to
   * match against — so whether a given locator names a real finding is not knowable at this point
   * and is left to the review that decides it (#548). Hence no "done", and no count.
   */
  static final String CLEAR_DIRECTIVE_ACK =
      "The next review will close every previous finding this comment names by its `path:line` and"
          + " title; anything it does not name stays open.";

  /**
   * Acknowledgement for a directive that names no {@code path:line} at all. Unlike the general
   * case, this outcome <em>is</em> knowable from the comment alone — naming a finding requires its
   * locator ({@link FollowUpAnalyzer#namesALocator}) — so the reply says plainly that nothing will
   * be cleared rather than leaving a maintainer who mistyped or omitted the locator to discover it
   * from a review that changes nothing.
   */
  static String clearDirectiveNoLocatorAck(BotIdentity botIdentity) {
    return "That comment names no finding, so nothing will be cleared. Name each one by its"
        + " `path:line` and title exactly as the summary prints it — for example `@"
        + botIdentity.primaryMention()
        + " resolved src/main/java/com/example/Widget.java:42 — Missing null check`.";
  }

  /**
   * Acknowledgement for a directive whose only locator-shaped naming reads as a spaced line range —
   * the shape a digit-leading title produces, since {@code path:line — <title>} is spelled
   * identically to a range up to the character after the separator. Whether it is a range or a
   * title is not knowable here (no round is loaded, so there is no title to match), but the
   * clearing path can tell: it clears only the summary's own printed row — the em dash followed by
   * the finding's full title. So this reply names the ambiguity and states both outcomes rather
   * than claiming no finding was named — the previous reply for this shape, which was wrong about
   * the reason and left the maintainer re-sending a directive that failed the same way (#653).
   */
  static final String CLEAR_DIRECTIVE_AMBIGUOUS_RANGE_ACK =
      "A line number followed by a spaced separator and another number reads as a line range, and"
          + " a range names no single finding. The one exception is the summary's own row: when an"
          + " em dash (—) after the line number is followed by the finding's full title exactly as"
          + " the summary prints it, the next review will still close that finding. Anything else"
          + " — a real range, a shortened title, or a dotted spelling — clears nothing; name each"
          + " finding by its `path:line` and full title as printed.";

  /**
   * Acknowledgement for a directive whose author the clearing path will not honour. Reaching this
   * method already means the commenter is authorized to address the bot, but {@link
   * ManualReviewAuthorizer} admits a login on the manual-trigger allowlist whatever its access,
   * while the clear itself requires confirmed write access ({@link #holdsWriteAccess}) — the README
   * says the allowlist "does not extend" to the directive. Without this branch such a commenter was
   * told the next review would close what they named, and then nothing was cleared. Like the
   * no-locator case the outcome is knowable from the comment alone, so the reply states it rather
   * than leaving it to be discovered.
   */
  static String clearDirectiveUnauthorizedAck(BotIdentity botIdentity) {
    return "Clearing a finding takes write access on this repository, so nothing will be cleared"
        + " by that comment. Ask someone with write access to post the same `@"
        + botIdentity.primaryMention()
        + " resolved <path>:<line> — <title>` directive.";
  }

  /**
   * Acknowledgement for an {@code @thrillhousebot declined} comment that names at least one locator
   * — the decline directive's counterpart of {@link #CLEAR_DIRECTIVE_ACK}, under the same limit
   * (#709): it says what the next review will evaluate, never that a decline was recorded or that
   * its reason passed, because neither is knowable before a review has loaded the round.
   */
  static final String DECLINE_DIRECTIVE_ACK =
      "The next review will record every previous finding this comment names by its `path:line`"
          + " and title as declined, checking the reason written below each against the reviewed"
          + " code; anything it does not name stays open.";

  /** The decline counterpart of {@link #clearDirectiveNoLocatorAck}. */
  static String declineDirectiveNoLocatorAck(BotIdentity botIdentity) {
    return "That comment names no finding, so nothing will be declined. Name each one by its"
        + " `path:line` and title exactly as the summary prints it, with the reason on the lines"
        + " that follow — for example `@"
        + botIdentity.primaryMention()
        + " declined src/main/java/com/example/Widget.java:42 — Missing null check`.";
  }

  /** The decline counterpart of {@link #CLEAR_DIRECTIVE_AMBIGUOUS_RANGE_ACK}. */
  static final String DECLINE_DIRECTIVE_AMBIGUOUS_RANGE_ACK =
      "A line number followed by a spaced separator and another number reads as a line range, and"
          + " a range names no single finding. The one exception is the summary's own row: when an"
          + " em dash (—) after the line number is followed by the finding's full title exactly as"
          + " the summary prints it, the next review will still record that finding as declined."
          + " Anything else — a real range, a shortened title, or a dotted spelling — declines"
          + " nothing; name each finding by its `path:line` and full title as printed.";

  /** The decline counterpart of {@link #clearDirectiveUnauthorizedAck}. */
  static String declineDirectiveUnauthorizedAck(BotIdentity botIdentity) {
    return "Declining a finding takes write access on this repository, so nothing will be declined"
        + " by that comment. Ask someone with write access to post the same `@"
        + botIdentity.primaryMention()
        + " declined <path>:<line> — <title>` directive.";
  }

  /** Acknowledgement for a comment mixing {@code resolved} and {@code declined} directives. */
  static final String MIXED_DIRECTIVE_ACK =
      OutdatedOutputHider.NEXT_REVIEW_OPENING
          + "close every previous finding named by a `resolved` directive and record every previous"
          + " finding named by a `declined` directive as declined, checking the reason written"
          + " below each against the reviewed code; anything not named stays open.";

  /** The mixed-directive counterpart of {@link #clearDirectiveNoLocatorAck}. */
  static String mixedDirectiveNoLocatorAck(BotIdentity botIdentity) {
    return "That comment names no finding, so nothing will be cleared or declined. Name each one"
        + " by its `path:line` and title exactly as the summary prints it — for example `@"
        + botIdentity.primaryMention()
        + " resolved src/main/java/com/example/Widget.java:42 — Missing null check` or `@"
        + botIdentity.primaryMention()
        + " declined src/main/java/com/example/Widget.java:42 — Missing null check` with the"
        + " reason on the lines that follow.";
  }

  /** The mixed-directive counterpart of {@link #CLEAR_DIRECTIVE_AMBIGUOUS_RANGE_ACK}. */
  static final String MIXED_DIRECTIVE_AMBIGUOUS_RANGE_ACK =
      "A line number followed by a spaced separator and another number reads as a line range, and"
          + " a range names no single finding. The one exception is the summary's own row: when an"
          + " em dash (—) after the line number is followed by the finding's full title exactly as"
          + " the summary prints it, the next review will still apply that directive to the"
          + " finding. Anything else — a real range, a shortened title, or a dotted spelling —"
          + " changes nothing; name each finding by its `path:line` and full title as printed.";

  /** The mixed-directive counterpart of {@link #clearDirectiveUnauthorizedAck}. */
  static String mixedDirectiveUnauthorizedAck(BotIdentity botIdentity) {
    return "Clearing or declining a finding takes write access on this repository, so nothing will"
        + " be cleared or declined by that comment. Ask someone with write access to post the same"
        + " `@"
        + botIdentity.primaryMention()
        + " resolved` or `@"
        + botIdentity.primaryMention()
        + " declined` directive.";
  }

  private enum DirectiveKind {
    CLEAR("clear"),
    DECLINE("decline"),
    MIXED("mixed");

    private final String label;

    DirectiveKind(String label) {
      this.label = label;
    }

    /** The kind of a comment that holds {@code uses}, at least one. */
    static DirectiveKind of(List<FollowUpAnalyzer.DirectiveUse> uses) {
      var words = uses.stream().map(FollowUpAnalyzer.DirectiveUse::word).distinct().toList();
      if (words.size() > 1) {
        return MIXED;
      }
      return FollowUpAnalyzer.CLEAR_WORD.equals(words.getFirst()) ? CLEAR : DECLINE;
    }

    String label() {
      return label;
    }
  }

  private void handleMention(String auth, ReplyTask task) {
    var uses = FollowUpAnalyzer.directiveUses(task.question(), botIdentity);
    if (!uses.isEmpty()) {
      acknowledgeDirective(auth, task, uses);
      return;
    }
    var diff = fetchDiff(auth, task);
    String reply =
        generateReply(
            task.question(),
            PromptSections.prContext(task.prTitle(), task.prDescription()),
            findingsNamedIn(task, diff),
            diff.text(),
            "",
            diff.paths());
    if (reply == null) {
      return;
    }
    // Append the partial-coverage disclosure (empty unless the diff was line-capped), so a large-PR
    // answer is never presented as derived from the whole change — matching every other surface.
    commentClient.createComment(
        auth,
        ACCEPT,
        task.owner(),
        task.repo(),
        task.prNumber(),
        new GitHubCommentClient.CreateCommentRequest(reply + diff.disclosure()));
    Log.infof(
        "Posted conversational reply to mention on %s/%s #%d",
        task.owner(), task.repo(), task.prNumber());
  }

  /**
   * Whether the commenter holds write access to the repository, by the collaborator-permission
   * answer: the rule the review itself applies to a clear or decline directive ({@link
   * VerifiedWriters}). An acknowledgement decided by the comment's association alone promised a
   * closure to an organization member or invited collaborator with read access, which the review
   * then refused.
   */
  private boolean holdsWriteAccess(ReplyTask task) {
    return authorizer.holdsWriteAccess(
        task.owner(),
        task.repo(),
        task.installationId(),
        task.commenterLogin(),
        task.authorAssociation());
  }

  /**
   * Posts the deterministic acknowledgement for a comment's directives. It is decided by whether
   * the author can be honoured at all ({@link #holdsWriteAccess}) and by what the comment names,
   * the same for each kind of comment, and only the prose differs (#709, #1725). A comment whose
   * lines are meant as directives and cannot be read as one gets the form that works, never a model
   * reply, which would not see the findings (#1652).
   */
  private void acknowledgeDirective(
      String auth, ReplyTask task, List<FollowUpAnalyzer.DirectiveUse> uses) {
    var read = uses.stream().filter(FollowUpAnalyzer.DirectiveUse::read).toList();
    var kind = DirectiveKind.of(read.isEmpty() ? uses : read);
    boolean mayAct = holdsWriteAccess(task);
    String ack;
    if (!mayAct) {
      ack = unauthorizedAck(kind);
    } else if (read.isEmpty()) {
      ack = recordedAck(task, DirectiveFeedback.unreadDirectiveAck(botIdentity));
    } else {
      ack = recordedAck(task, ackWithoutRecord(task.question(), kind));
    }
    commentClient.createComment(
        auth,
        ACCEPT,
        task.owner(),
        task.repo(),
        task.prNumber(),
        new GitHubCommentClient.CreateCommentRequest(ack));
    Log.infof(
        "Acknowledged a maintainer %s directive on %s/%s #%d (read: %b, may act: %b)",
        kind.label(), task.owner(), task.repo(), task.prNumber(), !read.isEmpty(), mayAct);
  }

  private String unauthorizedAck(DirectiveKind kind) {
    return switch (kind) {
      case CLEAR -> clearDirectiveUnauthorizedAck(botIdentity);
      case DECLINE -> declineDirectiveUnauthorizedAck(botIdentity);
      case MIXED -> mixedDirectiveUnauthorizedAck(botIdentity);
    };
  }

  /** What can be said of a directive from the comment alone. */
  private String ackWithoutRecord(String question, DirectiveKind kind) {
    if (FollowUpAnalyzer.namesALocator(question)) {
      return generalAck(kind);
    }
    return FollowUpAnalyzer.namesOnlyAmbiguousRanges(question)
        ? ambiguousRangeAck(kind)
        : noLocatorAck(kind);
  }

  private static String generalAck(DirectiveKind kind) {
    return switch (kind) {
      case CLEAR -> CLEAR_DIRECTIVE_ACK;
      case DECLINE -> DECLINE_DIRECTIVE_ACK;
      case MIXED -> MIXED_DIRECTIVE_ACK;
    };
  }

  private static String ambiguousRangeAck(DirectiveKind kind) {
    return switch (kind) {
      case CLEAR -> CLEAR_DIRECTIVE_AMBIGUOUS_RANGE_ACK;
      case DECLINE -> DECLINE_DIRECTIVE_AMBIGUOUS_RANGE_ACK;
      case MIXED -> MIXED_DIRECTIVE_AMBIGUOUS_RANGE_ACK;
    };
  }

  private String noLocatorAck(DirectiveKind kind) {
    return switch (kind) {
      case CLEAR -> clearDirectiveNoLocatorAck(botIdentity);
      case DECLINE -> declineDirectiveNoLocatorAck(botIdentity);
      case MIXED -> mixedDirectiveNoLocatorAck(botIdentity);
    };
  }

  /** Said when the stored findings could not be read, which is not that there are none. */
  static final String RECORD_UNREAD_NOTE =
      "The findings on record could not be read just now, so this reply cannot say which ones the"
          + " comment names.";

  /**
   * The acknowledgement that names what the comment matched among the stored findings (#1463), or
   * {@code withoutRecord} when none are stored or they cannot be read, then with a word on that.
   */
  private String recordedAck(ReplyTask task, String withoutRecord) {
    return storedFindings(task)
        .map(
            rows -> DirectiveFeedback.ack(task.question(), botIdentity, rows).orElse(withoutRecord))
        .orElseGet(() -> withoutRecord + "\n\n" + RECORD_UNREAD_NOTE);
  }

  /** The pull request's stored findings, or empty when they cannot be read. */
  private Optional<Collection<FindingLedger.Row>> storedFindings(ReplyTask task) {
    try {
      var scope = new RepoScope(task.installationId(), task.repositoryId());
      return Optional.of(findingStates.load(scope, task.prNumber()).values());
    } catch (RuntimeException e) {
      Log.warnf(
          "Could not read the finding states of %s/%s #%d for a reply: %s",
          task.owner(), task.repo(), task.prNumber(), LogSafe.oneLine(e.toString()));
      return Optional.empty();
    }
  }

  /**
   * The open findings a mention names by {@code path:line}, so that the model does not answer that
   * it cannot see them (#1652). Empty for anyone without write access.
   */
  private String findingsNamedIn(ReplyTask task, MentionDiff diff) {
    if (!FollowUpAnalyzer.LOCATOR_SHAPE.matcher(task.question()).find()) {
      return "";
    }
    var named =
        storedFindings(task)
            .map(
                rows ->
                    DirectiveFeedback.openNamedIn(
                        task.question(), botIdentity, rows, withheldFor(task, diff)))
            .orElse("");
    return named.isEmpty() || !holdsWriteAccess(task) ? "" : named;
  }

  /**
   * Where a line ends as {@link String#lines()} reads it: after a line feed, or after a carriage
   * return that no line feed follows. A split here keeps each break with the line it ends.
   */
  private static final Pattern LINE_END = Pattern.compile("(?<=\\n)|(?<=\\r)(?!\\n)");

  /**
   * {@code reply} with the summary's heading, where it is the reply's first line of text, written
   * as text and not as a heading, and with the summary marker, where it is the reply's first line,
   * written as text and not as a hidden line. A comment of the bot's that opens with the marker is
   * a summary, the branded one included, and one that opens with that heading is how a summary
   * posted before 0.7.0 is recognized ({@link ReviewContextLoader#isBotSummaryComment}); a reply
   * must never be taken for the summary.
   */
  static String notTheSummary(String reply) {
    if (!ReviewContextLoader.isBotSummaryComment(reply)) {
      return reply;
    }
    // The lines isBotSummaryComment reads, each with the break that ends it, which is kept.
    var lines = LINE_END.split(reply, -1);
    if (lines[0].strip().equals(PrSummaryGenerator.SUMMARY_MARKER)) {
      // With the marker written as text, the reply's first line of text is that marker: no
      // heading further down makes it the summary, and the reply keeps what it quotes.
      lines[0] = lines[0].replace("<", "&lt;");
      return String.join("", lines);
    }
    // Only the first line of text no quote marker opens, the one read for the heading: a heading
    // further down is the reply's own.
    IntStream.range(0, lines.length)
        .filter(i -> !lines[i].isBlank() && !lines[i].strip().startsWith(">"))
        .boxed()
        .findFirst()
        .filter(i -> lines[i].strip().equals(PrSummaryGenerator.SUMMARY_HEADING))
        .ifPresent(
            i -> {
              var at = lines[i].indexOf('#');
              lines[i] = lines[i].substring(0, at) + "\\" + lines[i].substring(at);
            });
    return String.join("", lines);
  }

  /**
   * Calls the assistant with already-raw inputs, escaping each for templating. Null on failure. A
   * call that spent its whole cap reasoning is repeated once at a lower effort, metered as its own
   * ledger run (#1175).
   */
  private String generateReply(
      String question,
      String prContext,
      String finding,
      String codeContext,
      String thread,
      Set<String> realPaths) {
    var runKey = tokenLedger.openRun();
    try {
      String reply =
          AiResponses.textOrThrowOnTruncation(
              ReasoningRepeat.outsideReview(
                  "Maintainer reply",
                  () ->
                      replyAssistant.reply(
                          PromptTemplateEscaper.escape(question),
                          PromptTemplateEscaper.escape(prContext),
                          PromptTemplateEscaper.escape(finding),
                          // codeContext is the diff/hunk under discussion: fence it byte-exact.
                          PromptTemplateEscaper.fence(codeContext),
                          PromptTemplateEscaper.escape(thread)),
                  config,
                  true,
                  tokenLedger,
                  runKey),
              "Maintainer reply",
              // ReplyAssistant is bound to the concise named model, so the cap that can cut this
              // call is REVIEW_CONCISE_MAX_OUTPUT_TOKENS, not the active model's.
              responseCaps.forLane(AiResponses.ModelLane.CONCISE));
      if (reply == null || reply.isBlank()) {
        Log.debug("Reply assistant produced an empty reply — posting nothing");
        return null;
      }
      // The reply model reads the finding it answers for, which may carry the review prompt's
      // vocabulary from a round posted before the guard existed; it must not echo it (#950).
      // The paths the reply can really be about are passed, so a file of this pull request that
      // happens to be named like the prompt's example locator is kept.
      // The reply is the model's markdown, posted as prose: it must not notify anyone it names.
      return notTheSummary(
          MarkdownSafe.prose(
              PromptLabelScrubber.scrub(CombiningMarks.bounded(reply.strip()), realPaths)));
    } catch (AiResponseTruncatedException e) {
      // Named separately from the generic failure: the cause is a cap the operator set, not a
      // provider error, and the message says which knob to raise.
      Log.warnf("Reply assistant — posting nothing. %s", e.getMessage());
      return null;
    } catch (RuntimeException e) {
      Log.warn("Reply assistant call failed — posting nothing", e);
      return null;
    } finally {
      tokenLedger.clear(runKey);
    }
  }

  private List<GitHubReviewClient.PullRequestComment> listReviewComments(String auth, ReplyTask t) {
    // The client walks every page, so the reply context sees the whole thread, not just page 1.
    try {
      return reviewClient.listPullRequestComments(auth, ACCEPT, t.owner(), t.repo(), t.prNumber());
    } catch (RuntimeException e) {
      Log.warn("Failed to list PR review comments for reply context", e);
      return List.of();
    }
  }

  private static GitHubReviewClient.PullRequestComment findRoot(
      List<GitHubReviewClient.PullRequestComment> comments, Long rootCommentId) {
    if (rootCommentId == null) {
      return null;
    }
    return comments.stream().filter(c -> c.id() == rootCommentId).findFirst().orElse(null);
  }

  /**
   * Replies already on this thread, oldest first, excluding the message that triggered the reply.
   */
  private static String renderThread(
      List<GitHubReviewClient.PullRequestComment> comments, ReplyTask task) {
    long rootCommentId = task.rootCommentId();
    long triggeringCommentId = task.triggeringCommentId();
    var sb = new StringBuilder();
    for (var c : comments) {
      if (c.inReplyToId() == null
          || c.inReplyToId() != rootCommentId
          || c.id() == triggeringCommentId) {
        continue;
      }
      String author = c.user() != null ? c.user().login() : "unknown";
      sb.append("- @").append(author).append(": ").append(c.body()).append("\n");
    }
    return sb.toString();
  }

  /**
   * The rendered PR diff handed to the reply model, plus any partial-coverage disclosure to append
   * to the posted answer ({@code ""} when nothing was omitted).
   */
  private record MentionDiff(
      String text,
      String disclosure,
      Set<String> paths,
      Set<String> withheldNames,
      boolean listed) {
    static final MentionDiff EMPTY = new MentionDiff("", "", Set.of(), Set.of(), false);
  }

  /**
   * The files whose stored findings a mention's reply is given without a model's title (#1959):
   * those on the list, either name of a withheld file among the changed files {@code diff} listed,
   * and, when they could not be listed while a list is in force, every file.
   */
  private Predicate<String> withheldFor(ReplyTask task, MentionDiff diff) {
    var withheld = diffFormatter.withheld(repoSettings(task));
    if (!diff.listed() && !withheld.isEmpty()) {
      return path -> true;
    }
    return path -> withheld.withholds(path) || diff.withheldNames().contains(path);
  }

  /**
   * What a reply on a thread ends with when the pull request's files could not be listed: the reply
   * was then written without the thread's code, which a reader could not otherwise tell.
   */
  static final String FILES_NOT_LISTED_NOTE =
      "\n\n_The pull request's files could not be listed, so this answer was written without the"
          + " thread's code._";

  private static String ownComment(String body, boolean withheld) {
    return withheld ? WithheldFiles.commentForPrompt(body) : body;
  }

  /** {@code comments} without the bot's own when the thread's file is withheld. */
  private List<GitHubReviewClient.PullRequestComment> threadFor(
      List<GitHubReviewClient.PullRequestComment> comments, boolean withheld) {
    return withheld ? comments.stream().filter(comment -> !isFromBot(comment)).toList() : comments;
  }

  /** What may be sent of the file a thread is on. */
  private enum ThreadFile {
    /** Its lines may be sent: no list is in force, or the file is on none. */
    SENT,
    /** Its content is withheld from the model, or with a list in force the file is not known. */
    WITHHELD,
    /**
     * The pull request's files could not be listed, so whether the file is a withheld one under
     * another name is not known. Nothing of it is sent, and the posted reply says so.
     */
    NOT_LISTED
  }

  /**
   * Whether the thread {@code root} opens is on a file whose content is withheld from the model: by
   * its path, or as either name of a withheld file the pull request renames, for which the changed
   * files are listed, one read of GitHub for a reply. With no list in force nothing is asked.
   */
  private ThreadFile threadFile(
      String auth, ReplyTask task, GitHubReviewClient.PullRequestComment root) {
    var withheld = diffFormatter.withheld(repoSettings(task));
    if (withheld.isEmpty()) {
      return ThreadFile.SENT;
    }
    var path = root == null ? null : root.path();
    if (path == null || withheld.withholds(path)) {
      return ThreadFile.WITHHELD;
    }
    try {
      var files =
          prClient.getPullRequestFiles(auth, ACCEPT, task.owner(), task.repo(), task.prNumber());
      return withheld.screen(files).refuses(path) ? ThreadFile.WITHHELD : ThreadFile.SENT;
    } catch (RuntimeException e) {
      Log.warnf(
          "Could not list the files of %s/%s #%d for a thread reply; sending none of the thread's"
              + " file: %s",
          task.owner(), task.repo(), task.prNumber(), LogSafe.oneLine(e.getMessage()));
      return ThreadFile.NOT_LISTED;
    }
  }

  /**
   * The repository's own settings, from the base repository's default branch (no ref pinned), so a
   * fork cannot bring its own; the deployment's alone when they cannot be read.
   */
  private RepoSettings repoSettings(ReplyTask task) {
    return SoftLoaders.repoSettings(
        repoSettingsResolver,
        task.owner(),
        task.repo(),
        null,
        task.installationId(),
        "mention reply");
  }

  private MentionDiff fetchDiff(String auth, ReplyTask task) {
    try {
      var listed =
          prClient.getPullRequestFiles(auth, ACCEPT, task.owner(), task.repo(), task.prNumber());
      // Honor the repository's own ignore globs (#51) — the same trust boundary the review path and
      // every on-request command respect (#468/#469). A path a maintainer excluded in
      // .github/thrillhousebot.yml must not reach the model on a bot-mention reply. Resolved from
      // the base repo's default branch (no ref pinned), so a fork PR cannot inject its own ignore
      // list; fails soft to the global list, so a config load failure degrades rather than drops
      // the reply.
      var repoSettings = repoSettings(task);
      // #1959: the content of a withheld file is taken out before the diff is rendered.
      var files = diffFormatter.withheld(repoSettings).screen(listed).files();
      var globs = diffFormatter.ignoreGlobs(repoSettings.ignoredFiles());
      var reviewable = diffFormatter.reviewableFiles(files, globs);
      // buildDiffStringWithStats keeps the omitted-file count the stats-free overload discarded, so
      // a line-capped diff can be disclosed instead of silently answered from a partial view.
      var formatted = diffFormatter.buildDiffStringWithStats(files, reviewable);
      String disclosure =
          formatted.truncated() ? ReviewResult.truncationDisclosure(formatted.omittedFiles()) : "";
      var paths =
          files.stream()
              .map(GitHubPullRequestClient.FileDiff::filename)
              .filter(Objects::nonNull)
              .collect(Collectors.toUnmodifiableSet());
      return new MentionDiff(
          formatted.text(), disclosure, paths, WithheldFiles.namesOf(files), true);
    } catch (RuntimeException e) {
      Log.warn("Failed to fetch PR diff for mention reply, continuing without it", e);
      return MentionDiff.EMPTY;
    }
  }
}
