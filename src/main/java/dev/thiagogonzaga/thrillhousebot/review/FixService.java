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

import dev.thiagogonzaga.thrillhousebot.LogSafe;
import dev.thiagogonzaga.thrillhousebot.config.ActiveModelSettings;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ReviewExecutor;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGitDataClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubUrls;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.ProjectStackResolver;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettingsResolver;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiResponses;
import dev.thiagogonzaga.thrillhousebot.review.ai.FixGenerator;
import dev.thiagogonzaga.thrillhousebot.review.ai.FixResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.FixResponseParser;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReasoningRepeat;
import dev.thiagogonzaga.thrillhousebot.review.ai.ResponseCaps;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.webhook.TriggerDetector;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.control.ActivateRequestContext;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import org.eclipse.microprofile.rest.client.inject.RestClient;

/**
 * Authors the change that resolves one review finding, driven by the opt-in {@code /fix} command on
 * a finding thread: it asks the {@link FixGenerator} for verbatim search/replace edits over the
 * PR's current files, applies them, commits the result to a {@code thrillhousebot/*} branch via the
 * Git Data API, and opens a clearly attributed PR targeting the reviewed PR's branch — so merging
 * the fix PR updates the original PR, and a human stays the one who merges. The {@code fix.enabled}
 * switch, the pause check, and write-access authorization are enforced by the webhook layer before
 * this runs.
 */
@ApplicationScoped
public class FixService {

  private static final String ACCEPT = "application/vnd.github+json";
  private static final String COMMAND = "/fix";
  private static final String CLOSED = "closed";
  private static final String ASSISTANT = COMMAND + " assistant";

  /** The start of every branch name this service pushes, inside the bot's own namespace. */
  private static final String BRANCH_NAME_PREFIX = "fix-";

  /** Namespace of every branch this service pushes; never a branch a human owns. */
  static final String BRANCH_PREFIX = GitHubGitDataClient.BOT_BRANCH_NAMESPACE + BRANCH_NAME_PREFIX;

  // Bounds on the file contents handed to the model. The flagged file always goes first; further
  // changed files ride along until a cap is hit, so the single-shot call stays within budget.
  private static final int MAX_CONTEXT_FILES = 8;
  private static final int MAX_FILE_CHARS = 40_000;
  private static final int MAX_TOTAL_CONTEXT_CHARS = 120_000;

  /**
   * The generic wording for a fix: the start of the fix commit's subject and the fix pull request's
   * title, and what the body says it proposes when the model gives no summary.
   */
  private static final String GENERIC_CHANGE = "proposed fix for a review finding";

  /** How every reply to a failure a second attempt may get past ends. */
  private static final String TRY_AGAIN = "Please try `/fix` again.";

  /** How a reply of {@code botName}'s to a {@code /fix} opens. */
  private static String opening(String botName) {
    return "🔧 " + botName;
  }

  static String noThread(String botName) {
    return opening(botName) + " could not load this finding thread to draft a fix. " + TRY_AGAIN;
  }

  static String notAFinding(String botName) {
    return "🔧 `/fix` works on a specific finding: reply `/fix` on "
        + BrandChrome.withArticle(botName)
        + " finding thread (an inline review comment the bot opened). This thread was not opened"
        + " by "
        + botName
        + ", so there is no finding to fix here.";
  }

  static String noPrDetails(String botName) {
    return opening(botName) + " could not load this pull request to draft a fix. " + TRY_AGAIN;
  }

  private static String declined(String botName) {
    return opening(botName) + " declined to draft a fix for this finding.";
  }

  static String defaultBranchHead(String botName) {
    return declined(botName)
        + " A fix pull request targets this pull request's head branch, which is the"
        + " repository's default branch, and `/fix` does not open one against the default"
        + " branch.";
  }

  static String defaultBranchUnknown(String botName) {
    return declined(botName)
        + " The repository's default branch is not known, and `/fix` does not open a pull request"
        + " without knowing its base is not the default branch.";
  }

  static final String CLOSED_PR =
      "🔒 This pull request is closed or merged, so `/fix` did nothing. Reopen it and reply `/fix`"
          + " on the finding thread again to get a fix.";

  static String notUtf8(String botName) {
    return opening(botName)
        + " cannot fix a file that is not valid UTF-8 text: `/fix` only commits a file it can read"
        + " and write back byte for byte, so nothing was committed — that change needs a person.";
  }

  static String forkUnsupported(String botName) {
    return opening(botName)
        + " cannot open fix PRs for pull requests from a fork — it can only push branches to this"
        + " repository.";
  }

  static String filesNotListed(String botName) {
    return opening(botName)
        + " could not list this pull request's files, which it needs to tell which of them it"
        + " may read. "
        + TRY_AGAIN;
  }

  static String noFileContext(String botName) {
    return opening(botName)
        + " could not load the affected file contents to draft a fix. "
        + TRY_AGAIN;
  }

  static String generationFailed(String botName) {
    return opening(botName) + " could not draft a fix for this finding. " + TRY_AGAIN;
  }

  static String editMismatch(String botName) {
    return opening(botName)
        + " drafted a fix, but it no longer matches the current files — this usually happens after"
        + " a new push to the PR. "
        + TRY_AGAIN;
  }

  static String protectedPath(String botName) {
    return opening(botName)
        + " drafted a fix that touches repository automation or ownership files (anything under"
        + " `.github/`, or a `CODEOWNERS` file). `/fix` never writes those, so nothing was"
        + " committed — that change needs a person.";
  }

  static String disabled(String botName) {
    return "🚫 `/fix` is disabled on this "
        + botName
        + " deployment. An administrator can turn it on with"
        + " `thrillhousebot.review.fix.enabled=true`.";
  }

  static String pathCheckFailed(String botName) {
    return opening(botName)
        + " drafted a fix that adds a file, but could not confirm with GitHub that the path is"
        + " free, so nothing was committed. "
        + TRY_AGAIN;
  }

  static String modeCheckFailed(String botName) {
    return opening(botName)
        + " drafted a fix, but could not confirm with GitHub that every edited file is a regular"
        + " or executable file, so nothing was committed. "
        + TRY_AGAIN;
  }

  static String pushFailed(String botName) {
    return opening(botName)
        + " drafted the fix but could not push the branch or open the PR. Check that the GitHub App"
        + " has the **contents: write** permission, then try `/fix` again.";
  }

  static String prDisclaimer(String botName) {
    return "> ⚠️ **AI-generated fix.** "
        + botName
        + "'s changes are advisory — review, test, and adjust before merging. Close this PR to"
        + " discard the proposal.";
  }

  private final ExecutorService executor;
  private final GitHubAuthClient authClient;
  private final GitHubPullRequestClient prClient;
  private final GitHubReviewClient reviewClient;
  private final GitHubGitDataClient gitDataClient;
  private final ReviewDiffFormatter diffFormatter;
  private final InstructionsResolver instructionsResolver;
  private final RepoSettingsResolver repoSettingsResolver;
  private final ProjectStackResolver projectStackResolver;
  private final FixGenerator fixGenerator;
  private final FixResponseParser parser;
  private final ThrillhouseConfig config;
  private final ActiveModelSettings activeModel;
  private final ReviewTokenLedger tokenLedger;
  private final TriggerDetector triggerDetector;
  private final BotIdentity botIdentity;

  @Inject
  public FixService(
      @ReviewExecutor ExecutorService executor,
      GitHubAuthClient authClient,
      GitHubPullRequestClient prClient,
      @RestClient GitHubReviewClient reviewClient,
      @RestClient GitHubGitDataClient gitDataClient,
      ReviewDiffFormatter diffFormatter,
      InstructionsResolver instructionsResolver,
      RepoSettingsResolver repoSettingsResolver,
      ProjectStackResolver projectStackResolver,
      FixGenerator fixGenerator,
      FixResponseParser parser,
      ThrillhouseConfig config,
      ActiveModelSettings activeModel,
      ReviewTokenLedger tokenLedger,
      TriggerDetector triggerDetector,
      BotIdentity botIdentity) {
    this.executor = executor;
    this.authClient = authClient;
    this.prClient = prClient;
    this.reviewClient = reviewClient;
    this.gitDataClient = gitDataClient;
    this.diffFormatter = diffFormatter;
    this.instructionsResolver = instructionsResolver;
    this.repoSettingsResolver = repoSettingsResolver;
    this.projectStackResolver = projectStackResolver;
    this.fixGenerator = fixGenerator;
    this.parser = parser;
    this.config = config;
    this.activeModel = activeModel;
    this.tokenLedger = tokenLedger;
    this.triggerDetector = triggerDetector;
    this.botIdentity = botIdentity;
  }

  /** The bot's name as the replies and the fix pull request write it. */
  private String botName() {
    return BrandChrome.proseName(botIdentity);
  }

  /**
   * Coordinates of one {@code /fix} request: the PR, the requesting user, and the finding thread
   * ({@code rootCommentId} anchors the reply; {@code path} is the file the thread sits on).
   */
  public record FixTask(
      String owner,
      String repo,
      int prNumber,
      String defaultBranch,
      long installationId,
      String login,
      long rootCommentId,
      String path) {}

  /** Runs the fix asynchronously off the webhook ACK path; see {@link #dispatch}. */
  public boolean handle(FixTask task) {
    return dispatch(task, () -> execute(task));
  }

  /**
   * Queues {@code work} on the review executor.
   *
   * @return {@code false} when the executor rejected it (it is shutting down), so nothing will run:
   *     the webhook entry then rolls its dedupe back and a redelivery can retry.
   */
  private boolean dispatch(FixTask task, Runnable work) {
    try {
      executor.execute(work);
      return true;
    } catch (RejectedExecutionException e) {
      Log.warnf(
          e,
          "Failed to queue /fix for %s/%s #%d — executor rejected task",
          task.owner(),
          task.repo(),
          task.prNumber());
      return false;
    }
  }

  /**
   * Answers a {@code /fix} on a finding thread while the feature is off, so the command does not
   * read as a hang. The caller has already checked the requester's write access: an unauthorized
   * commenter must not be able to make the bot post.
   */
  public boolean declineDisabled(FixTask task) {
    return dispatch(task, () -> tryReply(task, disabled(botName())));
  }

  /** Visible for tests: performs the whole fix on the calling thread. */
  @ActivateRequestContext
  void execute(FixTask task) {
    var botName = botName();
    try {
      var auth = authClient.getAuthHeader(task.installationId(), task.repo());

      var root = loadThreadRoot(auth, task);
      if (root == null) {
        reply(auth, task, noThread(botName));
        return;
      }
      // A /fix that opens its own inline thread, or is replied on a person's thread, names no
      // finding: its root is the command text or someone's remark. Say so before any model call.
      if (root.user() == null || !triggerDetector.isBotComment(root.user().login())) {
        reply(auth, task, notAFinding(botName));
        return;
      }
      var pr =
          SoftLoaders.pullRequest(
              prClient, auth, task.owner(), task.repo(), task.prNumber(), COMMAND);
      if (pr == null || pr.head() == null || isBlank(pr.head().sha()) || isBlank(pr.head().ref())) {
        reply(auth, task, noPrDetails(botName));
        return;
      }
      var decline = declineBeforeDrafting(task, pr, botName);
      if (decline != null) {
        reply(auth, task, decline);
        return;
      }

      var listed =
          SoftLoaders.listedFiles(
              prClient, auth, target(task), task.prNumber(), COMMAND, withheld(task));
      if (listed.isEmpty() && !withheld(task).isEmpty()) {
        // #1959: without the list, a withheld file a rename took off its name is not known, and
        // the thread's own file is read by its path.
        reply(auth, task, filesNotListed(botName));
        return;
      }
      var files = listed.orElse(List.of());
      var reviewable = diffFormatter.reviewableFiles(files);
      // #1959: a withheld file the pull request renames is read under neither of its names.
      var withheldNames = WithheldFiles.namesOf(files);
      var finding = findingBody(root, task, withheldNames);
      var context = loadContext(auth, task, pr.head().sha(), reviewable, withheldNames);
      if (context.notUtf8().contains(task.path())) {
        reply(auth, task, notUtf8(botName));
        return;
      }
      if (context.text().isEmpty()) {
        reply(auth, task, noFileContext(botName));
        return;
      }

      var response =
          generateOrReportFailure(auth, task, finding, files, reviewable, context.text(), pr);
      if (response == null) {
        return;
      }
      if (response.edits().isEmpty()) {
        reply(auth, task, declinedMessage(response, botName));
        return;
      }
      // The cap is in files, not edits: several replace edits on one path are one edited file.
      int maxEditedFiles = config.review().fix().maxEditedFiles();
      long editedFiles =
          response.edits().stream()
              .filter(FixResponse.FileEdit::isApplicable)
              .map(edit -> edit.file().strip())
              .distinct()
              .count();
      if (editedFiles > maxEditedFiles) {
        reply(
            auth,
            task,
            "🔧 The drafted fix would touch "
                + editedFiles
                + " files, more than the configured limit of "
                + maxEditedFiles
                + " — a change that broad deserves a human. No branch was created.");
        return;
      }

      applyAndOpenFixPr(auth, task, pr, response, context);
    } catch (RuntimeException e) {
      Log.warnf(
          e, "Failed to handle /fix on %s/%s #%d", task.owner(), task.repo(), task.prNumber());
      tryReply(task, generationFailed(botName));
    }
  }

  /**
   * Applies the drafted edits to the files the model saw and opens the fix pull request; replies
   * with the reason instead when the edits do not apply.
   */
  private void applyAndOpenFixPr(
      String auth,
      FixTask task,
      GitHubPullRequestClient.PullRequestDetails pr,
      FixResponse response,
      FileContext context) {
    Map<String, String> changed;
    Map<String, String> modes;
    try {
      for (var edit : response.edits()) {
        if (edit.file() != null && context.notUtf8().contains(edit.file().strip())) {
          throw new EditApplicationException(
              "edit targets a file that is not UTF-8", notUtf8(botName()));
        }
      }
      changed =
          context.withOwnLineBreaks(
              applyEdits(auth, task, pr.head().sha(), context.text(), response.edits()));
      modes = fileModes(auth, task, pr.head().sha(), context.text(), changed);
    } catch (EditApplicationException e) {
      Log.infof(
          "/fix edits did not apply on %s/%s #%d: %s",
          task.owner(), task.repo(), task.prNumber(), LogSafe.oneLine(e.getMessage()));
      reply(auth, task, e.userMessage);
      return;
    }
    openFixPr(auth, task, pr, response, changed, modes);
  }

  /**
   * The reply that declines the fix before any file is read or the model is called, or {@code null}
   * when the pull request may get one.
   */
  private static String declineBeforeDrafting(
      FixTask task, GitHubPullRequestClient.PullRequestDetails pr, String botName) {
    // A merged pull request is closed too. A state GitHub does not give is not taken for one.
    if (CLOSED.equalsIgnoreCase(pr.state())) {
      return CLOSED_PR;
    }
    if (isForkPr(task, pr)) {
      return forkUnsupported(botName);
    }
    // The fix pull request's body carries the model's text, and GitHub acts on the closing
    // keywords in the body of a pull request whose base is the default branch. With the default
    // branch unknown, nothing shows that the base is not it.
    if (isBlank(task.defaultBranch())) {
      return defaultBranchUnknown(botName);
    }
    if (pr.head().ref().equals(task.defaultBranch())) {
      return defaultBranchHead(botName);
    }
    return null;
  }

  /** The finding thread's root comment, or {@code null} when it cannot be read or is empty. */
  private GitHubReviewClient.PullRequestComment loadThreadRoot(String auth, FixTask task) {
    try {
      var root =
          reviewClient.getPullRequestComment(
              auth, ACCEPT, task.owner(), task.repo(), task.rootCommentId());
      return root == null || isBlank(root.body()) ? null : root;
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Failed to load finding thread %d for /fix on %s/%s #%d",
          task.rootCommentId(),
          task.owner(),
          task.repo(),
          task.prNumber());
      return null;
    }
  }

  /**
   * The finding as the prompt carries it: the file it sits on, then the root comment's body. Of a
   * comment on a file whose content is withheld, by the list or as one of {@code withheldNames},
   * only what {@link WithheldFiles#commentForPrompt} leaves: it may quote the file (#1959).
   */
  private String findingBody(
      GitHubReviewClient.PullRequestComment root, FixTask task, Set<String> withheldNames) {
    var file = isBlank(root.path()) ? task.path() : root.path();
    boolean withheld = withheldNames.contains(file) || withheld(task).withholds(file);
    return "File: "
        + (file == null ? "(unknown)" : file)
        + "\n\n"
        + (withheld ? WithheldFiles.commentForPrompt(root.body()) : root.body());
  }

  /**
   * Whether the PR's head may live in another repository. The bot can only push branches to the
   * repository it is installed on, so fork PRs are declined instead of failing on the ref write. A
   * head whose repository GitHub does not name (a deleted fork has none) is not known to be this
   * repository, so it is declined the same way.
   */
  private static boolean isForkPr(FixTask task, GitHubPullRequestClient.PullRequestDetails pr) {
    var headRepo = pr.head().repo();
    return headRepo == null
        || isBlank(headRepo.fullName())
        || !headRepo.fullName().equalsIgnoreCase(task.owner() + "/" + task.repo());
  }

  /**
   * The files loaded for the prompt.
   *
   * @param text each file's text by path, in prompt order; a file whose line breaks are all CRLF is
   *     held with LF ones, as the model sees it
   * @param crlf the paths whose line breaks are all CRLF, written back with them
   * @param notUtf8 the paths left out because they are not valid UTF-8 text: decoding them would
   *     replace bytes the fix never meant to change, so they are never edited
   */
  private record FileContext(Map<String, String> text, Set<String> crlf, Set<String> notUtf8) {

    /** {@code changed} with each CRLF file's line breaks turned back into CRLF. */
    Map<String, String> withOwnLineBreaks(Map<String, String> changed) {
      var written = new LinkedHashMap<String, String>();
      changed.forEach(
          (path, content) ->
              written.put(
                  path,
                  crlf.contains(path)
                      ? content.replace("\r\n", "\n").replace("\n", "\r\n")
                      : content));
      return written;
    }
  }

  /**
   * Full current contents of the flagged file plus further changed files, keyed by path in prompt
   * order, bounded by {@link #MAX_CONTEXT_FILES}/{@link #MAX_FILE_CHARS}/{@link
   * #MAX_TOTAL_CONTEXT_CHARS}. Only files loaded here may be edited by a replace, so the applied
   * fix can never drift from what the model saw.
   */
  private FileContext loadContext(
      String auth,
      FixTask task,
      String headSha,
      List<GitHubPullRequestClient.FileDiff> reviewable,
      Set<String> withheldNames) {
    var candidates = contextCandidates(task, reviewable);
    candidates.removeAll(withheldNames);
    var contents = new LinkedHashMap<String, String>();
    var crlf = new HashSet<String>();
    var notUtf8 = new HashSet<String>();
    int totalChars = 0;
    for (var path : candidates) {
      if (contents.size() >= MAX_CONTEXT_FILES || totalChars >= MAX_TOTAL_CONTEXT_CHARS) {
        break;
      }
      var text = readContextFile(auth, task, path, headSha, notUtf8);
      if (text != null) {
        if (breaksAreAllCrlf(text)) {
          crlf.add(path);
          text = text.replace("\r\n", "\n");
        }
        if (text.length() <= MAX_FILE_CHARS) {
          contents.put(path, text);
          totalChars += text.length();
        }
      }
    }
    return new FileContext(contents, crlf, notUtf8);
  }

  /** The file's text, or {@code null} when it is missing or not valid UTF-8. */
  private String readContextFile(
      String auth, FixTask task, String path, String headSha, Set<String> notUtf8) {
    try {
      return loadFileContent(auth, task, path, headSha);
    } catch (CharacterCodingException _) {
      notUtf8.add(path);
      return null;
    }
  }

  /**
   * The paths whose contents the prompt may carry, in prompt order: the flagged file first, then
   * every changed file the pull request does not remove. Insertion-ordered, so a repeated path is
   * kept once.
   */
  private static Set<String> contextCandidates(
      FixTask task, List<GitHubPullRequestClient.FileDiff> reviewable) {
    var candidates = new LinkedHashSet<String>();
    if (!isBlank(task.path())) {
      candidates.add(task.path());
    }
    for (var file : reviewable) {
      if (!"removed".equals(file.status())) {
        candidates.add(file.filename());
      }
    }
    return candidates;
  }

  /**
   * One file's text at {@code ref}, or {@code null} when it cannot be read or its content is
   * withheld from the model by configuration.
   *
   * @throws CharacterCodingException when its bytes are not valid UTF-8
   */
  private String loadFileContent(String auth, FixTask task, String path, String ref)
      throws CharacterCodingException {
    if (withheld(task).withholds(path)) {
      // #1959: its content is never sent, so it is not read, and what was not read is not edited.
      return null;
    }
    byte[] bytes;
    try {
      var file = prClient.getFileContent(auth, ACCEPT, task.owner(), task.repo(), path, ref);
      if (file == null || file.content() == null) {
        return null;
      }
      bytes = Base64.getMimeDecoder().decode(file.content());
    } catch (RuntimeException e) {
      Log.debugf(e, "Could not load %s@%s for /fix context (skipping)", LogSafe.oneLine(path), ref);
      return null;
    }
    return decodeUtf8(bytes);
  }

  /**
   * {@code bytes} as UTF-8 text, refused when they are not valid UTF-8: a lenient decode would
   * replace each invalid byte, and the whole file is written back.
   */
  private static String decodeUtf8(byte[] bytes) throws CharacterCodingException {
    return StandardCharsets.UTF_8
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString();
  }

  /**
   * Whether {@code text} has line breaks and every one is CRLF, with no carriage return anywhere
   * else. Only such a file is shown with LF breaks and written back with CRLF ones; any other file
   * is edited as it is.
   */
  private static boolean breaksAreAllCrlf(String text) {
    var rest = text.replace("\r\n", "");
    return rest.length() < text.length() && rest.indexOf('\r') < 0 && rest.indexOf('\n') < 0;
  }

  /**
   * Builds the prompt, runs generation, and returns the parsed fix — posting the failure notice and
   * returning {@code null} when the diff build, model call, or parse throws, so the caller can bail
   * without a nested try.
   *
   * <p>The call is one run in {@link ReviewTokenLedger}, like every other on-request command, so
   * the spend ceiling counts it; a response cut at the active model's output cap is a failure, not
   * a half-written set of edits.
   */
  private FixResponse generateOrReportFailure(
      String auth,
      FixTask task,
      String finding,
      List<GitHubPullRequestClient.FileDiff> files,
      List<GitHubPullRequestClient.FileDiff> reviewable,
      Map<String, String> contents,
      GitHubPullRequestClient.PullRequestDetails pr) {
    var runKey = tokenLedger.openRun();
    try {
      var diff = diffFormatter.buildDiffStringWithStats(files, reviewable).text();
      var stack =
          withheld(task)
              .projectStack(
                  SoftLoaders.projectStack(
                      projectStackResolver,
                      task.owner(),
                      task.repo(),
                      task.defaultBranch(),
                      task.installationId(),
                      COMMAND));
      var instructions = buildInstructionsSection(task);
      var raw =
          AiResponses.textOrThrowOnTruncation(
              ReasoningRepeat.outsideReview(
                  ASSISTANT,
                  () ->
                      fixGenerator.generate(
                          PromptTemplateEscaper.fence(finding),
                          PromptTemplateEscaper.fence(contextBundle(contents)),
                          PromptTemplateEscaper.fence(diff),
                          PromptTemplateEscaper.fence(
                              PromptSections.prContext(pr.title(), pr.body())),
                          PromptTemplateEscaper.fence(stack),
                          instructions),
                  config,
                  false,
                  tokenLedger,
                  runKey),
              ASSISTANT,
              ResponseCaps.activeCap(activeModel));
      return parser.parse(raw);
    } catch (RuntimeException e) {
      Log.warnf(
          e, "Fix generation failed for %s/%s #%d", task.owner(), task.repo(), task.prNumber());
      reply(auth, task, generationFailed(botName()));
      return null;
    } finally {
      tokenLedger.clear(runKey);
    }
  }

  /** The CURRENT FILE CONTENTS prompt section: each file's full text under a FILE header. */
  private static String contextBundle(Map<String, String> contents) {
    var sb = new StringBuilder();
    contents.forEach(
        (path, text) ->
            sb.append("### FILE: ").append(path).append('\n').append(text).append('\n'));
    return sb.toString();
  }

  private static String declinedMessage(FixResponse response, String botName) {
    var message = new StringBuilder(declined(botName));
    if (!isBlank(response.notes())) {
      // The model's markdown, posted as prose: it notifies nobody it names and writes no tag.
      message.append("\n\n").append(MarkdownSafe.prose(response.notes().strip()));
    }
    return message.toString();
  }

  /** Thrown when an edit cannot be applied; {@code userMessage} is posted to the thread. */
  private static final class EditApplicationException extends RuntimeException {
    private final String userMessage;

    EditApplicationException(String logMessage, String userMessage) {
      super(logMessage);
      this.userMessage = userMessage;
    }
  }

  /**
   * Applies every edit and returns the new content per touched path. All-or-nothing on purpose: a
   * fix whose edits only partially apply is worse than no fix, so the first mismatch aborts.
   */
  private Map<String, String> applyEdits(
      String auth,
      FixTask task,
      String headSha,
      Map<String, String> contents,
      List<FixResponse.FileEdit> edits) {
    var changed = new LinkedHashMap<String, String>();
    for (var edit : edits) {
      if (!edit.isApplicable()) {
        throw new EditApplicationException(
            "edit missing file/search/replace", editMismatch(botName()));
      }
      var path = edit.file().strip();
      if (isProtectedPath(path)) {
        throw new EditApplicationException(
            "edit targets a protected path", protectedPath(botName()));
      }
      if (edit.isCreate()) {
        validateNewPath(auth, task, headSha, contents, changed, path);
        changed.put(path, edit.replace());
        continue;
      }
      var current = changed.containsKey(path) ? changed.get(path) : contents.get(path);
      if (current == null) {
        throw new EditApplicationException(
            "replace targets unloaded file " + path, editMismatch(botName()));
      }
      int first = current.indexOf(edit.search());
      if (first < 0 || current.indexOf(edit.search(), first + 1) >= 0) {
        throw new EditApplicationException(
            "search snippet not unique in " + path, editMismatch(botName()));
      }
      changed.put(
          path,
          current.substring(0, first)
              + edit.replace()
              + current.substring(first + edit.search().length()));
    }
    return changed;
  }

  /**
   * The git file mode to write each changed path with. A created file is a regular file; an edited
   * one keeps the mode it has at {@code headSha}, so a fix never clears a script's executable bit.
   * A file whose mode cannot be read, or that is a link or a submodule, abandons the fix: writing
   * it as a regular file would change what it is.
   */
  private Map<String, String> fileModes(
      String auth,
      FixTask task,
      String headSha,
      Map<String, String> contents,
      Map<String, String> changed) {
    Map<String, String> existing = null;
    var modes = new LinkedHashMap<String, String>();
    for (var path : changed.keySet()) {
      if (!contents.containsKey(path)) {
        modes.put(path, GitHubGitDataClient.TreeEntry.REGULAR_FILE);
        continue;
      }
      if (existing == null) {
        existing = modesAt(auth, task, headSha);
      }
      var mode = existing.get(path);
      if (!GitHubGitDataClient.TreeEntry.REGULAR_FILE.equals(mode)
          && !GitHubGitDataClient.TreeEntry.EXECUTABLE_FILE.equals(mode)) {
        throw new EditApplicationException(
            "edited file " + path + " has mode " + mode, modeCheckFailed(botName()));
      }
      modes.put(path, mode);
    }
    return modes;
  }

  /** The mode of every file GitHub lists in the tree at {@code ref}, keyed by path. */
  private Map<String, String> modesAt(String auth, FixTask task, String ref) {
    GitHubPullRequestClient.TreeResponse tree;
    try {
      tree = prClient.getTree(auth, ACCEPT, task.owner(), task.repo(), ref, "1");
    } catch (RuntimeException e) {
      throw new EditApplicationException(
          "could not read file modes: " + e, modeCheckFailed(botName()));
    }
    var modes = new HashMap<String, String>();
    if (tree != null) {
      // An entry without a path or a mode is kept as it is: no edited path reads it, and a path
      // listed without a mode reads as having none.
      for (var entry : tree.tree()) {
        modes.put(entry.path(), entry.mode());
      }
    }
    return modes;
  }

  /**
   * Whether {@code path} is one {@code /fix} never writes, create or replace: workflows and the
   * rest of {@code .github/}, and {@code CODEOWNERS} wherever it lives. The model reads text the
   * pull request's participants wrote, so what it may change is bounded here, in code, and not only
   * by the prompt.
   */
  static boolean isProtectedPath(String path) {
    // Compared segment by segment, with "." and empty ones dropped, so "./.github/x" and
    // ".github//x" are the same path here as they are to git.
    var segments =
        Arrays.stream(path.toLowerCase(Locale.ROOT).split("/"))
            .filter(segment -> !segment.isEmpty() && !segment.equals("."))
            .toList();
    return !segments.isEmpty()
        && (segments.getFirst().equals(".github") || segments.getLast().equals("codeowners"));
  }

  /**
   * Whether any {@code /}-separated segment of {@code path} is empty, {@code .} or {@code ..}. Two
   * dots inside a longer segment are an ordinary file name, so only a whole segment counts.
   */
  private static boolean hasEmptyOrDotSegment(String path) {
    for (var segment : path.split("/", -1)) {
      if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
        return true;
      }
    }
    return false;
  }

  /** Rejects created paths that escape the repo or collide with an existing file. */
  private void validateNewPath(
      String auth,
      FixTask task,
      String headSha,
      Map<String, String> contents,
      Map<String, String> changed,
      String path) {
    // An empty first segment is an absolute path and ".." climbs out of the repo; "." and empty
    // segments are spellings git would fold away, so a path that needs them is not one the model
    // was shown.
    if (path.contains("\\") || hasEmptyOrDotSegment(path)) {
      throw new EditApplicationException("unsafe created path " + path, editMismatch(botName()));
    }
    if (contents.containsKey(path) || changed.containsKey(path)) {
      throw new EditApplicationException(
          "created path already loaded: " + path, editMismatch(botName()));
    }
    if (!isAbsent(auth, task, path, headSha)) {
      throw new EditApplicationException(
          "created path already exists: " + path, editMismatch(botName()));
    }
  }

  /**
   * Whether GitHub says outright that {@code path} does not exist at {@code ref}. Only a 404 is
   * "absent": any other failure leaves the question open, and creating the file then could
   * overwrite one that is there, so the fix is abandoned instead.
   */
  private boolean isAbsent(String auth, FixTask task, String path, String ref) {
    try {
      prClient.getFileContent(auth, ACCEPT, task.owner(), task.repo(), path, ref);
      return false;
    } catch (WebApplicationException e) {
      if (e.getResponse().getStatus() == 404) {
        return true;
      }
      throw new EditApplicationException(
          "could not check created path: " + e, pathCheckFailed(botName()));
    } catch (RuntimeException e) {
      throw new EditApplicationException(
          "could not check created path: " + e, pathCheckFailed(botName()));
    }
  }

  /** Commits the changed files to a new bot branch and opens the attributed fix PR. */
  private void openFixPr(
      String auth,
      FixTask task,
      GitHubPullRequestClient.PullRequestDetails pr,
      FixResponse response,
      Map<String, String> changed,
      Map<String, String> modes) {
    try {
      var headSha = pr.head().sha();
      var baseTree = gitDataClient.getCommit(auth, ACCEPT, task.owner(), task.repo(), headSha);
      var entries =
          changed.entrySet().stream()
              .map(
                  e ->
                      GitHubGitDataClient.TreeEntry.file(
                          e.getKey(), modes.get(e.getKey()), e.getValue()))
              .toList();
      var tree =
          gitDataClient.createTree(
              auth,
              ACCEPT,
              task.owner(),
              task.repo(),
              new GitHubGitDataClient.CreateTreeRequest(baseTree.tree().sha(), entries));
      var commit =
          gitDataClient.createCommit(
              auth,
              ACCEPT,
              task.owner(),
              task.repo(),
              new GitHubGitDataClient.CreateCommitRequest(
                  commitMessage(task), tree.sha(), List.of(headSha)));
      var suffix =
          task.prNumber() + "-" + task.rootCommentId() + "-" + commit.sha().substring(0, 7);
      var name = BRANCH_NAME_PREFIX + suffix;
      var branch = BRANCH_PREFIX + suffix;
      gitDataClient.createRef(
          auth,
          ACCEPT,
          task.owner(),
          task.repo(),
          new GitHubGitDataClient.CreateRefRequest("refs/heads/" + branch, commit.sha()));

      var request =
          new GitHubGitDataClient.CreatePullRequestRequest(
              prTitle(task), prBody(task, pr, response, changed), branch, pr.head().ref(), true);
      var created = openPullRequestOrDeleteBranch(auth, task, request, name);
      if (created == null) {
        reply(auth, task, pushFailed(botName()));
        return;
      }

      Log.infof(
          "/fix opened PR #%d (branch %s) for finding thread %d on %s/%s #%d",
          created.number(),
          branch,
          task.rootCommentId(),
          task.owner(),
          task.repo(),
          task.prNumber());
      reply(
          auth,
          task,
          "🔧 Opened "
              + created.htmlUrl()
              + " with a proposed fix for this finding. It targets "
              + MarkdownSafe.codeSpan(pr.head().ref())
              + ", so merging it updates this PR. AI-generated — review before merging.");
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "/fix could not push the branch or open the PR on %s/%s #%d",
          task.owner(),
          task.repo(),
          task.prNumber());
      reply(auth, task, pushFailed(botName()));
    }
  }

  /**
   * Opens the fix pull request from the branch just created, or returns {@code null} when that
   * fails. The branch is deleted only when GitHub definitely refused the pull request, a
   * response-carrying 4xx, so a failed {@code /fix} leaves no branch behind in that case. A timeout
   * or a 5xx is left alone: the pull request may already exist, and deleting its branch would
   * remove it. A failed delete is logged.
   */
  private GitHubGitDataClient.CreatedPullRequest openPullRequestOrDeleteBranch(
      String auth,
      FixTask task,
      GitHubGitDataClient.CreatePullRequestRequest request,
      String branchName) {
    try {
      return gitDataClient.createPullRequest(auth, ACCEPT, task.owner(), task.repo(), request);
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "/fix could not open the pull request from %s on %s/%s #%d",
          request.head(),
          task.owner(),
          task.repo(),
          task.prNumber());
      if (pullRequestRefused(e)) {
        deleteFixBranch(auth, task, request, branchName);
      } else {
        Log.warnf(
            "/fix left branch %s on %s/%s #%d because opening the pull request may have succeeded",
            request.head(), task.owner(), task.repo(), task.prNumber());
      }
      return null;
    }
  }

  /** Whether GitHub's response shows the pull request was not created. */
  private static boolean pullRequestRefused(RuntimeException failure) {
    return ReviewPublisher.webApplicationFailure(failure)
        .map(WebApplicationException::getResponse)
        .map(Response::getStatus)
        .filter(status -> status >= 400 && status < 500)
        .isPresent();
  }

  private void deleteFixBranch(
      String auth,
      FixTask task,
      GitHubGitDataClient.CreatePullRequestRequest request,
      String branchName) {
    try {
      gitDataClient.deleteBotBranch(auth, ACCEPT, task.owner(), task.repo(), branchName);
    } catch (RuntimeException deleteFailure) {
      Log.warnf(
          deleteFailure,
          "/fix could not delete branch %s after the pull request failed on %s/%s #%d",
          request.head(),
          task.owner(),
          task.repo(),
          task.prNumber());
    }
  }

  /**
   * The fix commit's message: the fixed subject over a line naming the bot, as plain text that Git
   * keeps as written, so the name is the bot's display name with no markdown escape.
   */
  private String commitMessage(FixTask task) {
    return subjectLine(task)
        + "\n\nProposed by "
        + botIdentity.displayName()
        + " in response to a /fix request by @"
        + task.login()
        + " on "
        + task.owner()
        + "/"
        + task.repo()
        + "#"
        + task.prNumber()
        + ". AI-generated — review before merging.";
  }

  private static String prTitle(FixTask task) {
    return "🤖 Fix: " + subjectLine(task);
  }

  /**
   * The fix commit's subject and the fix pull request's title: fixed text naming the original pull
   * request. The model's summary is posted only in the body, where it is escaped as markdown.
   */
  private static String subjectLine(FixTask task) {
    return GENERIC_CHANGE + " on pull request #" + task.prNumber();
  }

  /** The model's summary on one line, or the generic wording when it is blank. */
  private static String summaryLine(FixResponse response) {
    var summary = response.summary();
    return isBlank(summary) ? GENERIC_CHANGE : MarkdownSafe.inline(summary);
  }

  private String prBody(
      FixTask task,
      GitHubPullRequestClient.PullRequestDetails pr,
      FixResponse response,
      Map<String, String> changed) {
    var threadUrl =
        GitHubUrls.pullRequest(task.owner(), task.repo(), task.prNumber())
            + "#discussion_r"
            + task.rootCommentId();
    var sb = new StringBuilder();
    sb.append("This PR was opened by ")
        .append(botName())
        .append(" in response to a `/fix` request by @")
        .append(task.login())
        .append(" on a review finding in #")
        .append(task.prNumber())
        .append(" ([finding thread](")
        .append(threadUrl)
        .append(")). It targets ")
        // A branch and a path are names the pull request's author chooses: posted as names.
        .append(MarkdownSafe.codeSpan(pr.head().ref()))
        .append(", so merging it updates #")
        .append(task.prNumber())
        .append(".\n\n");
    sb.append("### Proposed change\n").append(summaryLine(response)).append("\n\n");
    sb.append("**Files touched:**\n");
    changed
        .keySet()
        .forEach(path -> sb.append("- ").append(MarkdownSafe.codeSpan(path)).append('\n'));
    if (!isBlank(response.notes())) {
      sb.append("\n### Notes from the model\n")
          .append(MarkdownSafe.prose(response.notes().strip()))
          .append('\n');
    }
    sb.append('\n').append(prDisclaimer(botName()));
    return sb.toString();
  }

  // Command-specific guidance for the repository-instructions section.
  private static final String INSTRUCTIONS_GUIDANCE =
      "The repository maintainers have provided these guidelines; respect them when authoring"
          + " the fix.\n";

  /**
   * Pre-rendered, pre-escaped repository-instructions section, or empty when none is configured.
   */
  private String buildInstructionsSection(FixTask task) {
    var instructions =
        withheld(task)
            .instructions(
                SoftLoaders.instructions(
                    instructionsResolver,
                    task.owner(),
                    task.repo(),
                    task.defaultBranch(),
                    task.installationId(),
                    COMMAND));
    return PromptSections.instructionsSection(instructions, INSTRUCTIONS_GUIDANCE);
  }

  private static AbstractPrSuggestionGenerator.CommandTarget target(FixTask task) {
    return new AbstractPrSuggestionGenerator.CommandTarget(
        task.owner(), task.repo(), task.defaultBranch(), task.installationId());
  }

  /**
   * The files whose content is never sent to the model for the task's repository (#1959); the
   * settings behind it are cached, so each reader asks for itself.
   */
  private WithheldFiles.Globs withheld(FixTask task) {
    return SoftLoaders.withheld(diffFormatter, repoSettingsResolver, target(task), COMMAND);
  }

  /** Posts a reply into the finding thread; failures are logged, never propagated. */
  private void reply(String auth, FixTask task, String body) {
    try {
      reviewClient.replyToReviewComment(
          auth,
          ACCEPT,
          task.owner(),
          task.repo(),
          task.prNumber(),
          task.rootCommentId(),
          new GitHubReviewClient.ReplyToReviewCommentRequest(body));
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Failed to post /fix reply on %s/%s #%d thread %d",
          task.owner(),
          task.repo(),
          task.prNumber(),
          task.rootCommentId());
    }
  }

  /** Best-effort failure reply for the outer catch, where even the auth header may be at fault. */
  private void tryReply(FixTask task, String body) {
    try {
      reply(authClient.getAuthHeader(task.installationId(), task.repo()), task, body);
    } catch (RuntimeException e) {
      Log.debugf(e, "Could not post /fix failure reply on %s/%s", task.owner(), task.repo());
    }
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
