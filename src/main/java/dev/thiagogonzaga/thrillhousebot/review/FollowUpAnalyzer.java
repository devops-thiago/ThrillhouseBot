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
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/** Analyzes follow-up reviews by comparing new findings against prior reviews. */
@ApplicationScoped
public class FollowUpAnalyzer {

  private static final String STATUS_UNRESOLVED = "unresolved";
  private static final String STATUS_RESOLVED = "resolved";
  private static final String STATUS_JUSTIFIED = "justified";

  /**
   * Synthetic status for a prior finding whose flagged code is no longer in the current diff — the
   * model never emits it; {@link #supersedeVanished} rewrites a stale {@code unresolved} to it so
   * the finding stops holding APPROVE while its outcome stays visible in the summary counts.
   */
  static final String STATUS_SUPERSEDED = "superseded";

  static final String SUPERSEDED_NOTE =
      "The code this finding targeted is no longer in this revision's diff (removed by a"
          + " force-push or a later commit) — superseded.";

  static final String HEAD_UNCHANGED_NOTE =
      "The head commit is the one the round that raised this finding reviewed, so its code cannot"
          + " have left the diff — still open.";

  private static final String PURE_RENAME_UNRESOLVED_NOTE =
      "The finding's file was renamed without content changes, so the finding remains unresolved.";

  /** What separates the words of a title: anything that is not a letter or a digit. */
  private static final Pattern NOT_A_WORD = Pattern.compile("[^\\p{L}\\p{N}]+");

  /**
   * The only statuses the prompt contract defines for {@code previous_findings_status} ("resolved"
   * | "unresolved" | "justified"). A value outside this set does not count as the model accounting
   * for a finding — see {@link #isRecognizedStatus}.
   */
  private static final Set<String> RECOGNIZED_STATUSES =
      Set.of(STATUS_RESOLVED, STATUS_JUSTIFIED, STATUS_UNRESOLVED);

  /**
   * {@code statuses} as the model may give them: {@code resolved}, {@code justified} and {@code
   * unresolved}, in any letter case. Anything else is read as {@code unresolved}, with its note:
   * the field is free text from the model, and a status the pipeline does not check against the
   * code or a maintainer's reply must not close a finding. In particular {@link #STATUS_SUPERSEDED}
   * is the bot's own conclusion that the flagged code left the diff ({@link #supersedeVanished}),
   * never the model's to give: a model that answered it for a blocker on an unchanged file had that
   * answer stored, and every later round read the stored round as a close.
   *
   * <p>An id gets at most one entry read that way, and none when the model also gave it a status
   * that can be read: answered {@code resolved} and, in a second entry, {@code superseded}, the
   * finding has its answer, and the entry that says nothing must not outvote it as an {@code
   * unresolved}. The same list when nothing changed.
   *
   * <p>The note of a finding declined on the PR conversation ({@link #conversationDeclinedNote}) is
   * written only by the bot itself, and a later round reads the decline by it ({@link
   * StoredHistory#isDeclined}), so a status given with those words loses them.
   */
  public static List<ReviewResponse.PreviousFindingStatus> asTheModelMayGive(
      List<ReviewResponse.PreviousFindingStatus> given, BotIdentity botIdentity) {
    if (given == null) {
      return given;
    }
    var statuses = withoutNote(conversationDeclinedNote(botIdentity), given);
    if (statuses.stream().allMatch(s -> isRecognizedStatus(s.status()))) {
      return statuses;
    }
    var answered =
        statuses.stream()
            .filter(s -> isRecognizedStatus(s.status()))
            .map(ReviewResponse.PreviousFindingStatus::id)
            .collect(Collectors.toCollection(HashSet::new));
    var read = new ArrayList<ReviewResponse.PreviousFindingStatus>(statuses.size());
    for (var status : statuses) {
      if (isRecognizedStatus(status.status())) {
        read.add(status);
      } else if (answered.add(status.id())) {
        read.add(
            new ReviewResponse.PreviousFindingStatus(
                status.id(), STATUS_UNRESOLVED, status.note(), status.key()));
      }
    }
    return List.copyOf(read);
  }

  /** {@code statuses} with {@code note} taken off each that carries it; the same list if none. */
  private static List<ReviewResponse.PreviousFindingStatus> withoutNote(
      String note, List<ReviewResponse.PreviousFindingStatus> statuses) {
    if (statuses.stream().noneMatch(s -> note.equals(s.note()))) {
      return statuses;
    }
    return statuses.stream()
        .map(
            s ->
                note.equals(s.note())
                    ? new ReviewResponse.PreviousFindingStatus(s.id(), s.status(), null, s.key())
                    : s)
        .toList();
  }

  /** Shared blank response for missing/unparseable persisted rounds (empty, never-null lists). */
  private static final ReviewResponse EMPTY_RESPONSE = ReviewResponse.builder().build();

  private final ObjectMapper mapper;

  /** Whether {@link #recheckDeclines} may override a maintainer decline; see the config key. */
  private final boolean declineRecheckEnabled;

  @Inject
  public FollowUpAnalyzer(ObjectMapper mapper, ThrillhouseConfig config) {
    this(mapper, config.review().declineRecheckEnabled());
  }

  /** Visible for tests; the decline re-check is on, matching the shipped default. */
  FollowUpAnalyzer(ObjectMapper mapper) {
    this(mapper, true);
  }

  /** Visible for tests: pins the decline re-check flag. */
  FollowUpAnalyzer(ObjectMapper mapper, boolean declineRecheckEnabled) {
    this.mapper = mapper;
    this.declineRecheckEnabled = declineRecheckEnabled;
  }

  /**
   * The pull request's inline review threads together with who is read in them: the comments, the
   * bot's own identity, which tells its findings from the replies under them, and the writers whose
   * replies count. The three are read together wherever a reply is weighed, so they travel as one
   * value (#1651).
   *
   * @param inlineComments the pull request's inline comments, as the round read them; {@code null}
   *     stays {@code null}, which the readers that tell "not read" from "none" rely on
   * @param botIdentity the identity the bot posts under
   * @param writers who was confirmed to have write access; a reply from anyone else settles nothing
   */
  public record ReplyThreads(
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    public ReplyThreads {
      inlineComments = inlineComments == null ? null : List.copyOf(inlineComments);
    }
  }

  /**
   * Builds a "previous findings" context string for the AI prompt. Prefers the structured findings
   * persisted from the previous review session; falls back to the last bot review body when no
   * structured response is available (e.g. sessions persisted before AI responses were stored).
   */
  public String buildPreviousFindingsContext(
      String previousAiResponseJson,
      List<GitHubReviewClient.ReviewResponse> priorReviews,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    return buildPreviousFindingsContext(
        previousAiResponseJson, priorReviews, List.of(), botIdentity, writers);
  }

  /**
   * Variant that also renders the reply threads under each finding's inline comment, so the model
   * can weigh maintainer responses (fix pushed, intentional, disputed) when assigning statuses.
   */
  public String buildPreviousFindingsContext(
      String previousAiResponseJson,
      List<GitHubReviewClient.ReviewResponse> priorReviews,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    return buildPreviousFindingsContext(
        previousAiResponseJson, priorReviews, inlineComments, List.of(), botIdentity, writers);
  }

  /**
   * Variant that additionally renders findings from review rounds older than the previous one.
   * Sessions only carry the immediately previous response, so a finding answered two rounds ago
   * would otherwise fall out of context. Older answered findings are listed unnumbered, outside
   * previous_findings_status.
   */
  public String buildPreviousFindingsContext(
      String previousAiResponseJson,
      List<GitHubReviewClient.ReviewResponse> priorReviews,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      List<String> olderAiResponseJsons,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    var previous = parseResponse(previousAiResponseJson);
    return buildPreviousFindingsContext(
        previous.findings(),
        isPersistedResponse(previous),
        priorReviews,
        inlineComments,
        parsePreviousResponses(olderAiResponseJsons),
        botIdentity,
        writers);
  }

  /**
   * Same as the JSON overload, but consumes findings already deserialized for this review so the
   * prior-response JSON is not re-parsed.
   *
   * <p>{@code previousResponsePersisted} is what keeps the review-body fallback in its lane. The
   * fallback exists for sessions that persisted no readable AI response at all; inferring that from
   * an empty rendering instead also caught the ordinary case of a persisted round that legitimately
   * found nothing, and fed the bot's own review prose back to the model under a header saying "the
   * following issues were flagged in the previous review" (#455). The two cases are told apart by
   * the caller, which knows which one it is in, not by the shape of the output.
   */
  public String buildPreviousFindingsContext(
      List<ReviewResponse.Finding> previousFindings,
      boolean previousResponsePersisted,
      List<GitHubReviewClient.ReviewResponse> priorReviews,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      List<ReviewResponse> olderAiResponses,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    return buildPreviousFindingsContext(
        previousFindings,
        previousResponsePersisted,
        priorReviews,
        new ReplyThreads(inlineComments, botIdentity, writers),
        olderAiResponses,
        Set.of(),
        List.of());
  }

  /**
   * Variant that skips prior findings a newer round already closed ({@code settledIds}, {@link
   * #settledPreviousIds}) so the model is not re-shown a finding that has been settled and asked to
   * re-account for it (#470). The settled entries keep their id slots — only their content is
   * omitted — so the surviving ids do not shift.
   *
   * <p>It also lists the findings earlier rounds left open ({@link #openEarlierRoundFindings}),
   * unnumbered and outside previous_findings_status like the answered ones, so a follow-up round
   * after one that raised something new is still told what is already posted (#939). Without it
   * those findings reach the model as never reported, and it raises them again.
   */
  public String buildPreviousFindingsContext(
      List<ReviewResponse.Finding> previousFindings,
      boolean previousResponsePersisted,
      List<GitHubReviewClient.ReviewResponse> priorReviews,
      ReplyThreads threads,
      List<ReviewResponse> olderAiResponses,
      Set<Integer> settledIds,
      List<ReviewResponse.Finding> openEarlier) {
    var inlineComments = threads.inlineComments();
    var botIdentity = threads.botIdentity();
    var writers = threads.writers();
    var structured =
        formatStructuredFindings(
            previousFindings, inlineComments, botIdentity, writers, settledIds);
    var answered = formatAnsweredEarlier(olderAiResponses, inlineComments, botIdentity, writers);
    var stillOpen =
        formatOpenEarlier(openEarlier, previousFindings, inlineComments, botIdentity, writers);
    if (!structured.isEmpty() || previousResponsePersisted) {
      return structured + stillOpen + answered;
    }
    var fallback = buildPreviousFindingsContext(priorReviews, botIdentity);
    return fallback + stillOpen + answered;
  }

  /**
   * Unnumbered list of the findings earlier rounds left open (#939). An entry the answered list
   * already carries (a maintainer replied on its thread) is left to that list, and one that is a
   * numbered finding, the same file, line and title, is left to the number, so no finding is shown
   * twice. One that only reads like a numbered finding is another open thread and is listed, and so
   * is one under the title of another entry on another line of the file: left out, the model was
   * never told not to raise it again.
   */
  private static String formatOpenEarlier(
      List<ReviewResponse.Finding> openEarlier,
      List<ReviewResponse.Finding> previousFindings,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    var sb = new StringBuilder();
    var seen = new HashSet<String>();
    for (var finding : openEarlier) {
      if (!seen.add(findingKey(finding))
          || answeredRootComment(finding, inlineComments, botIdentity, writers) != null
          || previousFindings.stream().anyMatch(numbered -> sameKey(finding, numbered))) {
        continue;
      }
      if (sb.isEmpty()) {
        sb.append("\nStill open from earlier rounds, each already posted on its own thread — do")
            .append(
                " NOT raise these again and do NOT include them in previous_findings_status:\n");
      }
      sb.append("- ")
          .append(finding.file())
          .append(":")
          .append(finding.line())
          .append(" — ")
          .append(finding.title())
          .append("\n");
    }
    return sb.toString();
  }

  /**
   * The prior round the current review reports on: the newest persisted round that actually raised
   * findings, or an empty list when none did.
   *
   * <p>A round that legitimately found nothing has no findings of its own to be reported on, so
   * treating it as "the previous round" evicted the still-open set entirely — the finding raised
   * two rounds ago dropped out of the prompt, out of {@code previous_findings_status}, and out of
   * every id-keyed consumer, and could never be marked resolved again (#455). Skipping such a round
   * carries the open set forward.
   *
   * <p>The round's own list is returned <em>whole</em>, deliberately: every id stays exactly the
   * 1-based position the finding had when it was posted, which is the index its inline comment's
   * hidden marker carries and the id space {@code previous_findings_status} references. Filtering
   * out findings a later round already closed would renumber the rest and break both.
   *
   * @param priorAiResponses every completed prior round's parsed response, newest first
   */
  public static List<ReviewResponse.Finding> effectivePreviousFindings(
      List<ReviewResponse> priorAiResponses) {
    var index = effectivePreviousRoundIndex(priorAiResponses);
    return index < 0 ? List.of() : priorAiResponses.get(index).findings();
  }

  /**
   * Position of {@link #effectivePreviousFindings}'s round in {@code priorAiResponses} (newest
   * first), or {@code -1} when no prior round raised anything. An absent list, and an absent slot
   * within one, count as rounds that raised nothing: this is the id space every downstream consumer
   * keys off, so it degrades to "no previous round" rather than failing the review — the same way
   * {@link #parsePreviousResponses} and {@link #toStatuses} treat absent input.
   */
  public static int effectivePreviousRoundIndex(List<ReviewResponse> priorAiResponses) {
    if (priorAiResponses == null) {
      return -1;
    }
    for (var i = 0; i < priorAiResponses.size(); i++) {
      var response = priorAiResponses.get(i);
      if (response != null && !response.findings().isEmpty()) {
        return i;
      }
    }
    return -1;
  }

  /**
   * Position of the round a follow-up compares itself with: {@link #effectivePreviousRoundIndex}'s,
   * else the newest stored round, which raised nothing; {@code 0} when there is neither. A round of
   * unrecorded findings ({@link UnrecordedFindings}) holds nothing but them. No list or slot is
   * absent in a review ({@link #parsePreviousResponses} and the context copy see to that); one that
   * is reads as there: no round, and a round that raised nothing.
   */
  public static int previousRoundIndex(List<ReviewResponse> priorAiResponses) {
    var effective = effectivePreviousRoundIndex(priorAiResponses);
    if (effective >= 0) {
      return effective;
    }
    if (priorAiResponses == null) {
      return 0;
    }
    for (var i = 0; i < priorAiResponses.size(); i++) {
      var response = priorAiResponses.get(i);
      if (response == null || response.unrecordedFindings().isEmpty()) {
        return i;
      }
    }
    return 0;
  }

  /**
   * Ids (1-based positions in the effective previous round) that a <em>newer</em> round already
   * closed with a resolved, justified or superseded status ({@link #closesStoredFinding}), and that
   * therefore must be treated as settled: not re-listed to the model as still open, and never
   * re-emitted as {@code superseded} when their code later leaves the diff.
   *
   * <p>The effective previous round is the newest round that raised findings, so every round newer
   * than it raised nothing and reports on it (ids reference that round). {@link
   * #effectivePreviousFindings} returns that round's list <em>whole</em> — ids stay stable — so a
   * later round's close is invisible to the id-keyed supersede/context passes; without this set
   * {@link #addUnreportedVanished} re-supersedes a finding a newer round already resolved, which
   * pins {@code hasSupersededPrevious} on and re-posts the summary every push while suppressing the
   * follow-up delta (#470). This is the same {@code closeAddressed} replay the backstop does.
   *
   * @param priorAiResponses every completed prior round's parsed response, newest first
   */
  public static Set<Integer> settledPreviousIds(List<ReviewResponse> priorAiResponses) {
    var index = effectivePreviousRoundIndex(priorAiResponses);
    if (index <= 0) {
      return Set.of();
    }
    var raisedKeys =
        priorAiResponses.get(index).findings().stream().map(FollowUpAnalyzer::findingKey).toList();
    var settled = new HashSet<Integer>();
    for (var i = 0; i < index; i++) {
      var round = priorAiResponses.get(i);
      if (round == null) {
        continue;
      }
      for (var status : round.previousFindingsStatus()) {
        if (closesStoredFinding(status)) {
          settled.add(status.id());
        }
      }
      // The backstop closes one of these too, when the model said nothing of it (#1437).
      for (var closed : round.closedEarlierRound()) {
        settled.add(raisedKeys.indexOf(findingKey(closed)) + 1);
      }
    }
    // A close of an older round's finding is no position in this one.
    settled.remove(0);
    return settled;
  }

  /**
   * Whether a parsed round is a response the bot actually persisted, as opposed to the shared blank
   * stand-in {@link #parseResponse} substitutes for a missing or unparseable one. Reference
   * identity is the discriminator on purpose: a round that legitimately found nothing parses into
   * its own instance — equal to the stand-in, but not the same object — and telling those two apart
   * is exactly what keeps the review-body fallback out of a zero-finding round. It also lets
   * callers reuse the single parse they already did rather than parsing the JSON a second time.
   *
   * <p>An absent response is the same absence a missing or unparseable one is, and so is not
   * persisted either.
   */
  public static boolean isPersistedResponse(ReviewResponse response) {
    return response != null && response != EMPTY_RESPONSE;
  }

  /**
   * Unnumbered list of findings from rounds before the previous one whose threads carry a human
   * reply. These were answered once; the model must not raise them again or include them in
   * previous_findings_status.
   */
  private String formatAnsweredEarlier(
      List<ReviewResponse> olderAiResponses,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    if (olderAiResponses == null || olderAiResponses.isEmpty()) {
      return "";
    }
    var sb = new StringBuilder();
    var seen = new HashSet<String>();
    for (var response : olderAiResponses) {
      for (var finding : response.findings()) {
        appendAnsweredEntry(sb, seen, finding, inlineComments, botIdentity, writers);
      }
    }
    return sb.toString();
  }

  /**
   * Matching is by file and title only: the hidden per-round comment markers reuse the same indices
   * every round, so an index-based match could bind an older finding to a newer round's unrelated
   * thread. Findings without both fields cannot be matched.
   */
  private static void appendAnsweredEntry(
      StringBuilder sb,
      Set<String> seen,
      ReviewResponse.Finding finding,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    if (finding.file() == null || finding.title() == null) {
      return;
    }
    if (!seen.add(answeredIdentity(finding))) {
      return;
    }
    Long rootId = answeredRootComment(finding, inlineComments, botIdentity, writers);
    if (rootId == null) {
      return;
    }
    if (sb.isEmpty()) {
      sb.append("\nAnswered in earlier rounds — do NOT raise these again and do NOT")
          .append(" include them in previous_findings_status:\n");
    }
    sb.append("- ")
        .append(finding.file())
        .append(":")
        .append(finding.line())
        .append(" — ")
        .append(finding.title())
        .append("\n");
    appendReplies(sb, rootId, inlineComments, botIdentity, writers);
  }

  /**
   * Numbered findings parsed from the previous session's persisted AI response. The numbers are the
   * ids the model references in previous_findings_status, and each carries its key ({@link
   * SuggestionFormatter#findingKey}, the one its thread marker holds), which the model echoes
   * beside the id so a swapped id is caught ({@link ModelStatusScreen}, #1322).
   */
  private String formatStructuredFindings(
      List<ReviewResponse.Finding> previous,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers,
      Set<Integer> settledIds) {
    if (previous == null || previous.isEmpty()) {
      return "";
    }
    // The prompt template provides the lead-in sentence; emit only the numbered findings
    var sb = new StringBuilder();
    var id = 1;
    for (var finding : previous) {
      // A finding a newer round already closed keeps its id slot, so the surviving ids do not
      // shift, but it is not re-shown as open for the model to re-account for. See issue 470.
      if (settledIds.contains(id)) {
        id++;
        continue;
      }
      appendNumberedEntry(sb, id, finding);
      appendThreadReplies(sb, finding, id, inlineComments, botIdentity, writers);
      id++;
    }
    return sb.toString();
  }

  /** One numbered entry: id, key, risk, location and title, then the description. */
  private static void appendNumberedEntry(
      StringBuilder sb, int id, ReviewResponse.Finding finding) {
    sb.append(id)
        .append(". (key ")
        .append(SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title()))
        .append(") [")
        .append(finding.risk() == null ? "UNKNOWN" : finding.risk().toUpperCase(Locale.ROOT))
        .append("] ")
        .append(finding.file())
        .append(":")
        .append(finding.line())
        .append(" — ")
        .append(finding.title())
        .append("\n");
    if (finding.description() != null && !finding.description().isBlank()) {
      sb.append("   ").append(finding.description()).append("\n");
    }
  }

  private static void appendThreadReplies(
      StringBuilder sb,
      ReviewResponse.Finding finding,
      int findingId,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    Long rootId = rootCommentId(finding, findingId, inlineComments, botIdentity);
    if (rootId == null) {
      return;
    }
    appendReplies(sb, rootId, inlineComments, botIdentity, writers);
  }

  /**
   * Marks a thread reply whose author is neither the bot nor a confirmed write-access holder. The
   * model still reads the reply, since it can point at real code, and the prompt tells it such a
   * reply declines nothing. The label is guidance only: the rule itself is enforced on the model's
   * answer ({@link #withoutUnconfirmedDeclines}).
   */
  static final String NO_WRITE_ACCESS_LABEL = " (no write access, context only)";

  private static void appendReplies(
      StringBuilder sb,
      Long rootId,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    List<GitHubReviewClient.PullRequestComment> replies =
        inlineComments.stream().filter(c -> rootId.equals(c.inReplyToId())).toList();
    if (replies.isEmpty()) {
      return;
    }
    sb.append("   Thread replies:\n");
    for (var reply : replies) {
      String author = reply.user() != null ? reply.user().login() : "unknown";
      boolean trusted =
          reply.user() != null
              && (botIdentity.matches(author)
                  || writers.isWriter(author, reply.authorAssociation()));
      sb.append("   - @")
          .append(author)
          .append(trusted ? "" : NO_WRITE_ACCESS_LABEL)
          .append(": ")
          .append(reply.body())
          .append("\n");
    }
  }

  /**
   * The bot's root inline comment for a finding, for prompt context ({@link #appendThreadReplies}),
   * thread resolution ({@link #matchFindingThreads}), and the decline re-check ({@link
   * #declineContradiction}). Marker indices are per-round 1-based positions, so index {@code N}
   * recurs every round; the same three-step content match {@link
   * #answeredRootComment(ReviewResponse.Finding, int, List, BotIdentity, VerifiedWriters)} uses for
   * the safety-critical clearing decision applies here so a summary-only finding (no inline thread
   * of its own that round, because {@link Finding#postsInline} routed it to the summary) does not
   * bind to an <em>earlier, unrelated</em> round's same-index thread (F2 — the sibling defect of
   * F5):
   *
   * <ol>
   *   <li>the finding's own {@code finding=N} thread ({@link #markerRootComment}: its key, or for a
   *       marker posted before #927 its title, or its description when it has no title, in the
   *       comment) — the unambiguous match;
   *   <li>otherwise, when a {@code finding=N} comment <em>does</em> exist on the file it belongs to
   *       a different finding (the index recurs across rounds), so nothing binds rather than
   *       binding to it;
   *   <li>only when no {@code finding=N} comment exists on the file at all does the title scan run,
   *       for genuinely pre-marker comments.
   * </ol>
   */
  private static Long rootCommentId(
      ReviewResponse.Finding finding,
      int findingId,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity) {
    Long own = markerRootComment(finding, findingId, inlineComments, botIdentity);
    if (own != null) {
      return own;
    }
    if (positionMarkedOnFile(finding, findingId, inlineComments, botIdentity)) {
      return null;
    }
    return rootCommentByTitle(finding, unmarked(inlineComments), botIdentity);
  }

  /**
   * The comments that carry no finding marker: the ones the title scan is for. A comment with a
   * marker is the thread of the finding its marker names, and a finding with no thread of its own
   * must not be read as posted, or as answered, on the strength of sharing a title with it.
   */
  private static List<GitHubReviewClient.PullRequestComment> unmarked(
      List<GitHubReviewClient.PullRequestComment> inlineComments) {
    var roots =
        inlineComments.stream()
            .filter(c -> c.inReplyToId() == null)
            .filter(
                c ->
                    c.body() != null
                        && SuggestionFormatter.parseFindingMarker(c.body()).isPresent())
            .map(GitHubReviewClient.PullRequestComment::id)
            .collect(Collectors.toSet());
    return inlineComments.stream()
        .filter(c -> !roots.contains(c.id()) && !roots.contains(c.inReplyToId()))
        .toList();
  }

  /**
   * The newest bot root comment on the finding's file that is the finding's own ({@link
   * #isOwnMarkedComment}): it carries the finding's key, or the finding's {@code findingId} marker
   * and its content, or {@code null} when none is. Markers reuse the same indices every review
   * round, so a PR with several rounds carries several comments with the same position; restricting
   * to the finding's file and taking the newest match binds the latest round's findings to their
   * own threads. Title-independent for a keyed marker, so it locates a null-title finding's thread
   * that {@link #rootCommentsByTitle} cannot.
   *
   * <p>Position and file alone are not enough when the finding had <em>no</em> thread of its own
   * that round (its line was outside the diff, so it was summary-only): the newest {@code
   * finding=N} comment on the file can then be an <em>earlier, unrelated</em> round's finding that
   * reused index {@code N}. So a match must also be the finding's own comment: a keyed marker by
   * its key alone, a marker posted before #927 by the finding's own content ({@link
   * #bodyCarriesOwnContent}: its title in the comment header, or its description when it has no
   * title). A pre-key finding with neither title nor description matches nothing, so the caller
   * holds rather than risks an over-clear.
   */
  private static Long markerRootComment(
      ReviewResponse.Finding finding,
      int findingId,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity) {
    var key = SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title());
    var own =
        botRootComments(inlineComments, botIdentity)
            .filter(c -> c.body() != null)
            .filter(c -> finding.file() == null || FilePaths.same(finding.file(), c.path()))
            .filter(c -> isOwnMarkedComment(finding, findingId, key, c.body()))
            .map(GitHubReviewClient.PullRequestComment::id)
            .toList();
    return own.isEmpty() ? null : own.get(own.size() - 1);
  }

  /**
   * Whether a marked comment is {@code finding}'s own: a keyed marker by its key, whatever position
   * it carries, since the key is the finding's file, line and title and a finding stored again at
   * another position keeps its thread; a marker posted before #927 by the position and the
   * finding's own content.
   */
  private static boolean isOwnMarkedComment(
      ReviewResponse.Finding finding, int findingId, String key, String body) {
    return SuggestionFormatter.parseFindingKey(body)
        .map(key::equals)
        .orElseGet(
            () ->
                SuggestionFormatter.parseFindingMarker(body).orElse(-1) == findingId
                    && bodyCarriesOwnContent(finding.title(), finding.description(), body));
  }

  /**
   * Whether any bot root comment on the finding's file carries its {@code findingId} position,
   * whoever's it is. Never a binding: the callers ask it only after {@link #markerRootComment}
   * found no own comment, and a {@code true} then means the position belongs to another finding (a
   * keyed one with a different key, or a pre-key one without this finding's content), so the title
   * scan for pre-marker comments must not run and bind this finding to it.
   */
  private static boolean positionMarkedOnFile(
      ReviewResponse.Finding finding,
      int findingId,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity) {
    return markedOnFile(finding, findingId, inlineComments, botIdentity).findAny().isPresent();
  }

  /**
   * Bot root comments on the finding's file whose marker carries {@code findingId}, oldest first.
   */
  private static Stream<GitHubReviewClient.PullRequestComment> markedOnFile(
      ReviewResponse.Finding finding,
      int findingId,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity) {
    return botRootComments(inlineComments, botIdentity)
        .filter(c -> c.body() != null)
        .filter(c -> SuggestionFormatter.parseFindingMarker(c.body()).orElse(-1) == findingId)
        .filter(c -> finding.file() == null || FilePaths.same(finding.file(), c.path()));
  }

  /**
   * Whether a comment carrying the finding's position is its own. A marker posted since #927
   * carries a key over the finding's file, line and title, which is unique across rounds: it
   * decides alone, and a different key is a different finding that reused the position. A marker
   * posted before carries none, and the finding's own content in the body decides ({@link
   * #bodyCarriesOwnContent}).
   */
  private static boolean isOwnComment(String title, String description, String key, String body) {
    return SuggestionFormatter.parseFindingKey(body)
        .map(key::equals)
        .orElseGet(() -> bodyCarriesOwnContent(title, description, body));
  }

  /**
   * The root of the thread a still-open finding was posted on (the newest when there are several),
   * or empty when it has none (#1436). The still-open set holds no round positions, so the thread
   * is found by the finding's own file and key or content ({@link #isOwnComment}), whatever
   * position its marker carries.
   */
  static Optional<Long> openFindingThread(
      Finding finding,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity) {
    var key = SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title());
    return botRootComments(inlineComments, botIdentity)
        .filter(c -> c.body() != null)
        .filter(c -> finding.file() == null || FilePaths.same(finding.file(), c.path()))
        .filter(c -> isOwnComment(finding.title(), finding.description(), key, c.body()))
        .map(GitHubReviewClient.PullRequestComment::id)
        .reduce((older, newer) -> newer);
  }

  /**
   * Whether {@code body} is this finding's own comment, judged by content the bot embeds in every
   * comment ({@link SuggestionFormatter#formatReviewComment}). It distinguishes the finding's own
   * thread from a <em>different</em> finding that reused the same marker index in an earlier round.
   *
   * <p>A titled finding is matched on the header framing {@code " — {title}**"}, not a bare title
   * substring, so a short title does not match an unrelated comment that merely mentions the word
   * and a title does not match a longer title that contains it as a prefix. A null-title finding
   * has no usable header title — the bot renders the literal {@code "null"}, which is too generic —
   * so it falls back to its description, which the bot prints verbatim in the body. A finding with
   * neither matches nothing, so the caller holds rather than risk an over-clear.
   */
  private static boolean bodyCarriesOwnContent(String title, String description, String body) {
    if (title != null && !title.isBlank()) {
      return printedForms(title)
          .anyMatch(
              form -> body.contains(" — " + form + "**") || body.contains(" · **" + form + "**"));
    }
    return description != null && !description.isBlank() && body.contains(description);
  }

  /**
   * Marker-free match for the latest round's findings: the newest bot root comment on the finding's
   * file whose body carries its title. The same title can exist once per review round, and the
   * newest comment is the one belonging to the round being analyzed.
   */
  private static Long rootCommentByTitle(
      ReviewResponse.Finding finding,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity) {
    List<Long> matches = rootCommentsByTitle(finding, inlineComments, botIdentity);
    return matches.isEmpty() ? null : matches.get(matches.size() - 1);
  }

  /**
   * The thread where a maintainer actually answered this finding, whichever round it was raised in.
   * Same-title threads exist once per round and not all of them carry the reply, so every match is
   * checked.
   */
  private static Long answeredRootComment(
      ReviewResponse.Finding finding,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    for (Long rootId : rootCommentsByTitle(finding, inlineComments, botIdentity)) {
      if (hasHumanReply(rootId, inlineComments, botIdentity, writers)) {
        return rootId;
      }
    }
    return null;
  }

  /**
   * Maintainer-reply check for a finding whose 1-based prompt {@code findingId} is known — the
   * backstop's newest-prior-round case. The finding's own {@code thrillhousebot:finding=N} marked
   * thread is authoritative: when one exists, only a reply on <em>it</em> clears the hold. The
   * marker is title-independent, so a {@code null}-title finding's thread is seen — the title-only
   * {@link #answeredRootComment(ReviewResponse.Finding, List, BotIdentity, VerifiedWriters)}
   * consults {@link #rootCommentsByTitle}, which returns {@code List.of()} for a null title and can
   * never find the reply, leaving the backstop to hold the finding every round with no human
   * escape. It also keeps a reply on a same-title sibling's thread (a different index) from
   * clearing this finding.
   *
   * <p>Because clearing the hold is the dangerous direction (over-clearing re-introduces the silent
   * approve-over-open), the marked thread must be the finding's own ({@link #markerRootComment}): a
   * thread-less finding (no inline comment that round) must not bind to an earlier round's
   * <em>different</em> finding that merely reuses index {@code N} on the same file and was
   * answered. A keyed marker decides by its key; for a marker posted before #927 the content key is
   * the finding's title in the comment header, or its description when it has no title — so a
   * null-title finding is matched by its own description rather than the recurring marker alone.
   *
   * <p>When no own-content match is found but a {@code finding=N} comment <em>does</em> exist on
   * the file, that comment belongs to a different finding (the index recurs across rounds), so the
   * hold stands — the title-only fallback must not bind to it. Only genuinely pre-marker comments,
   * with no marker for this index on the file at all, fall through to the title scan, where the
   * title is the only available key.
   */
  private static Long answeredRootComment(
      ReviewResponse.Finding finding,
      int findingId,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    Long own = markerRootComment(finding, findingId, inlineComments, botIdentity);
    if (own != null) {
      return hasHumanReply(own, inlineComments, botIdentity, writers) ? own : null;
    }
    if (positionMarkedOnFile(finding, findingId, inlineComments, botIdentity)) {
      return null;
    }
    return answeredRootComment(finding, unmarked(inlineComments), botIdentity, writers);
  }

  /** All bot root comments matching the finding's file and title, oldest first. */
  private static List<Long> rootCommentsByTitle(
      ReviewResponse.Finding finding,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity) {
    if (finding.title() == null || finding.file() == null) {
      return List.of();
    }
    return botRootComments(inlineComments, botIdentity)
        .filter(c -> FilePaths.same(finding.file(), c.path()))
        .filter(c -> c.body() != null && carriesTitle(c.body(), finding.title()))
        .map(GitHubReviewClient.PullRequestComment::id)
        .toList();
  }

  /** Whether {@code body} holds {@code title}, as the model wrote it or as the bot posts it. */
  private static boolean carriesTitle(String body, String title) {
    return printedForms(title).anyMatch(body::contains);
  }

  private static Stream<GitHubReviewClient.PullRequestComment> botRootComments(
      List<GitHubReviewClient.PullRequestComment> inlineComments, BotIdentity botIdentity) {
    return inlineComments.stream()
        .filter(c -> c.inReplyToId() == null)
        .filter(c -> c.user() != null && botIdentity.matches(c.user().login()));
  }

  /** Lines a finding may drift between revisions and still count as the same location. */
  static final int DUPLICATE_LINE_TOLERANCE = 3;

  /**
   * Deterministic backstop for re-raised findings: drops a new finding when a finding from ANY
   * prior round at the same location already has a maintainer reply on its thread. The prompt
   * forbids re-raising prior findings, but the model occasionally disobeys when it privately
   * disagrees with the reply — the human answered once and should not have to answer again. A prior
   * finding counts as the same when the titles describe the same defect (not severity alone), so
   * escalating the rating cannot bypass the drop.
   *
   * <p>A finding {@link #leftByFix left by the fix} of a prior finding this round resolves is kept
   * (#1388): it reports the defect the replacement code still has, which no open thread covers.
   * {@code lineResolver} tells such a finding from one that quotes code the pull request left as it
   * was.
   */
  public ReviewResponse dropRepliedDuplicates(
      ReviewResponse response,
      List<String> priorAiResponseJsons,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers,
      DiffLineResolver lineResolver) {
    if (response.findings().isEmpty() || inlineComments.isEmpty()) {
      return response;
    }
    List<List<ReviewResponse.Finding>> priorRounds = parseAllFindings(priorAiResponseJsons);
    if (priorRounds.stream().allMatch(List::isEmpty)) {
      return response;
    }

    var fixes = new Fixes(resolvedKeys(response.previousFindingsStatus()), lineResolver);
    var kept = new ArrayList<ReviewResponse.Finding>();
    var dropped = false;
    for (ReviewResponse.Finding finding : response.findings()) {
      ReviewResponse.Finding duplicateOf =
          findRepliedDuplicate(finding, priorRounds, inlineComments, botIdentity, writers, fixes);
      if (duplicateOf == null) {
        kept.add(finding);
        continue;
      }
      dropped = true;
      Log.infof(
          "Dropping re-raised finding '%s' (%s:%d) — a maintainer already replied to the prior"
              + " finding '%s' at the same location",
          LogSafe.oneLine(finding.title()),
          LogSafe.oneLine(finding.file()),
          finding.line(),
          LogSafe.oneLine(duplicateOf.title()));
    }
    if (!dropped) {
      return response;
    }
    return ReviewResponse.builder()
        .findings(kept)
        .previousFindingsStatus(response.previousFindingsStatus())
        .summary(FindingVerificationService.recount(response.summary(), kept))
        .build();
  }

  /**
   * Each prior round's findings, in the order of {@code aiResponseJsons} (newest first). A round
   * that raised none, or that cannot be read, keeps its place with no findings, so a round's
   * position here is the one {@link DiffLineResolver#fileChangeSince} reads. A finding a round
   * closed for one that is not stored is that round's here ({@link #closedForUnstored}): nothing
   * else stored says it was raised, and the reply that closed it is on its thread.
   */
  private List<List<ReviewResponse.Finding>> parseAllFindings(List<String> aiResponseJsons) {
    var rounds = parsePreviousResponses(aiResponseJsons);
    var closed = closedForUnstored(rounds);
    return IntStream.range(0, rounds.size())
        .mapToObj(
            i -> Stream.concat(rounds.get(i).findings().stream(), closed.get(i).stream()).toList())
        .toList();
  }

  /**
   * The findings each of {@code rounds} (newest first, as the result is) closed for a round that is
   * not stored (#1437): those the stored rounds before it did not hold open. One a stored round
   * raised and another closed may be among them, raised again since by the round that is missing.
   */
  private static List<List<ReviewResponse.Finding>> closedForUnstored(List<ReviewResponse> rounds) {
    var closed = new ArrayList<List<ReviewResponse.Finding>>();
    var open = new LinkedHashMap<String, OpenFinding>();
    var reportedRound = List.<ReviewResponse.Finding>of();
    for (var round : toChronological(rounds)) {
      var known = Set.copyOf(open.keySet());
      closed.add(
          round.closedEarlierRound().stream()
              .filter(finding -> finding.file() != null && !known.contains(findingKey(finding)))
              .toList());
      closeAddressed(open, reportedRound, round.previousFindingsStatus());
      closeEarlierRound(open, round.closedEarlierRound());
      addOpenFindings(open, round.findings(), 0, 0);
      if (!round.findings().isEmpty()) {
        reportedRound = round.findings();
      }
    }
    return closed.reversed();
  }

  /** {@code round} as a stored round's text, which {@link #parsePreviousResponses} reads back. */
  String asStoredJson(ReviewResponse round) {
    return mapper.writeValueAsString(round);
  }

  private static ReviewResponse.Finding findRepliedDuplicate(
      ReviewResponse.Finding finding,
      List<List<ReviewResponse.Finding>> priorRounds,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers,
      Fixes fixes) {
    for (var round = 0; round < priorRounds.size(); round++) {
      for (var prior : priorRounds.get(round)) {
        if (!isRepeat(finding, prior) || leftByFix(finding, prior, round, fixes)) {
          continue;
        }
        // Marker indices are only meaningful within their own round; across rounds the same index
        // names unrelated findings, so the thread is located by file and title instead.
        if (answeredRootComment(prior, inlineComments, botIdentity, writers) != null) {
          return prior;
        }
      }
    }
    return null;
  }

  /**
   * Drops a finding that is the same defect as an earlier one a maintainer closed with the resolved
   * directive on the PR conversation, while the earlier finding's file is unchanged since the round
   * that raised it (#1430). A finding with no thread can only be closed there, so {@link
   * #dropRepliedDuplicates} never sees it. A changed file, or one whose change cannot be told,
   * leaves the finding raised: a change can bring the defect back. So does a change to another file
   * the earlier finding names ({@link NamedFiles}). The "left by the fix" exception (#1388) has no
   * counterpart here, because no fix has touched a file that is unchanged.
   *
   * <p>A directive covers only the copies that were on the pull request when it was written ({@link
   * ConversationComments#since}). Once a changed file lets the finding be raised again, an old
   * directive that names the same line and title does not close the new one.
   *
   * <p>The round that raised the finding may not be stored (#1437). The round that closed it then
   * stands in for it, when it recorded that a directive on the conversation closed it ({@link
   * #isRecordedCleared}): that round read which directives covered it. When it only closed the
   * finding again, the files must be unchanged since the first close too ({@link
   * #unchangedSinceFirstClose}).
   *
   * @param priorRounds every completed prior round's parsed response, newest first, the order
   *     {@link DiffLineResolver#fileChangeSince} reads
   */
  static ReviewResponse withoutConversationCleared(
      ReviewResponse response,
      List<ReviewResponse> priorRounds,
      ConversationComments conversation,
      DiffLineResolver lineResolver,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    if (response.findings().isEmpty() || conversation.all().isEmpty()) {
      return response;
    }
    var kept = new ArrayList<ReviewResponse.Finding>();
    for (var finding : response.findings()) {
      var cleared =
          findClearedDuplicate(
              finding, priorRounds, conversation, lineResolver, botIdentity, writers);
      if (cleared == null) {
        kept.add(finding);
        continue;
      }
      Log.infof(
          "Dropping re-raised finding '%s' (%s:%d); a maintainer already cleared the prior finding"
              + " '%s' from the PR conversation and its file is unchanged since",
          LogSafe.oneLine(finding.title()),
          LogSafe.oneLine(finding.file()),
          finding.line(),
          LogSafe.oneLine(cleared.title()));
    }
    if (kept.size() == response.findings().size()) {
      return response;
    }
    return ReviewResponse.builder()
        .findings(kept)
        .previousFindingsStatus(response.previousFindingsStatus())
        .summary(FindingVerificationService.recount(response.summary(), kept))
        .build();
  }

  private static ReviewResponse.Finding findClearedDuplicate(
      ReviewResponse.Finding finding,
      List<ReviewResponse> priorRounds,
      ConversationComments conversation,
      DiffLineResolver lineResolver,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    var shared = sharedAcrossRounds(priorRounds);
    var closed = closedForUnstored(priorRounds);
    for (var round = 0; round < priorRounds.size(); round++) {
      var position = round;
      Predicate<ReviewResponse.Finding> repeated =
          prior -> isRepeat(finding, prior) && conversationMayName(prior, shared);
      var cleared =
          Stream.concat(
                  priorRounds.get(round).findings().stream()
                      .filter(repeated)
                      .filter(
                          prior ->
                              namedByClearDirective(
                                  prior,
                                  conversation.since(position, prior).after(),
                                  botIdentity,
                                  writers)),
                  closed.get(round).stream()
                      .filter(repeated)
                      .filter(
                          prior -> isRecordedCleared(priorRounds.get(position), prior, botIdentity))
                      .filter(
                          prior ->
                              namedByClearDirective(
                                  prior, conversation.all(), botIdentity, writers))
                      .filter(prior -> unchangedSinceFirstClose(prior, conversation, lineResolver)))
              // The file comparisons come last, like the one that ends the closed findings above:
              // they are the checks that can call GitHub.
              .filter(prior -> unchangedSince(position, prior, lineResolver))
              .filter(prior -> !NamedFiles.changedSince(position, prior, lineResolver))
              .findFirst();
      if (cleared.isPresent()) {
        return cleared.get();
      }
    }
    return null;
  }

  /**
   * Whether the files {@code prior} is about are as they were when it was first closed. The round
   * that recorded its close may have closed it again, for a review that was not stored, on files
   * pushed since: the directive is then about the files before that push (#1915).
   */
  private static boolean unchangedSinceFirstClose(
      ReviewResponse.Finding prior,
      ConversationComments conversation,
      DiffLineResolver lineResolver) {
    return conversation
        .firstClosedOn(prior)
        .map(
            head ->
                lineResolver.fileChangeSince(head, prior.file())
                        == DiffLineResolver.FileChange.UNCHANGED
                    && !NamedFiles.changedSince(head, prior, lineResolver))
        .orElse(true);
  }

  /**
   * Whether {@code round} recorded that a directive on the PR conversation closed {@code finding},
   * one of an older round ({@link ReviewResult#recordedResponse}).
   */
  private static boolean isRecordedCleared(
      ReviewResponse round, ReviewResponse.Finding finding, BotIdentity botIdentity) {
    var note = conversationClearedNote(botIdentity);
    var key = SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title());
    return round.previousFindingsStatus().stream()
        .anyMatch(status -> note.equals(status.note()) && key.equals(status.key()));
  }

  /**
   * The keys of the prior findings {@code statuses} mark resolved. The statuses reaching here were
   * screened ({@link ModelStatusScreen}): each echoes the key of the finding it names, so the key
   * names the finding whatever round raised it.
   */
  private static Set<String> resolvedKeys(List<ReviewResponse.PreviousFindingStatus> statuses) {
    var keys = new HashSet<String>();
    for (var status : statuses) {
      if (STATUS_RESOLVED.equalsIgnoreCase(status.status()) && status.key() != null) {
        keys.add(status.key().strip().toLowerCase(Locale.ROOT));
      }
    }
    return keys;
  }

  /**
   * What this round says was fixed, and the diff to hold a claimed gap against.
   *
   * @param resolvedNow the keys of the prior findings this round marks resolved
   * @param lineResolver the review's diff
   */
  record Fixes(Set<String> resolvedNow, DiffLineResolver lineResolver) {}

  /**
   * Whether {@code finding} reports what the fix of {@code prior} left in place (#1388): this round
   * marks {@code prior} resolved, and {@code finding} quotes code other than the code {@code prior}
   * quoted: neither quote holds the other, so a larger snippet around the prior code, or a part of
   * it, is still the prior code. The quote must also reach code the pull request adds ({@link
   * DiffLineResolver#quotesOnlyUnchangedLines}): a fix leaves its gap in the code it wrote, so a
   * quote of a neighbouring unchanged line is the prior finding again. Nor is the code a fix wrote
   * older than the finding it fixes: a quote that sits only on lines unchanged since the head of
   * the round that raised {@code prior}, the prior round at {@code priorRound} (newest first), is
   * the prior finding again too, though the pull request added those lines ({@link
   * DiffLineResolver#quotesOnlyLinesUnchangedSince}). A quote the diff cannot place is not held
   * against the finding, and neither is a round whose changed lines are not known. The fix replaced
   * the flagged code, and the replacement can carry the same defect class through another
   * mechanism, as the {@code madeOn} rewrite on #1342 matched names by substring where the code it
   * replaced attributed every call to every file. That finding names the same defect and so reads
   * as a re-raise, yet it is about other code, and the prior's thread is about to close. A finding
   * with no quote cannot show it is about other code, so it is still read as a re-raise.
   */
  static boolean leftByFix(
      ReviewResponse.Finding finding, ReviewResponse.Finding prior, int priorRound, Fixes fixes) {
    if (finding.suggestionOld() == null || finding.suggestionOld().isBlank()) {
      return false;
    }
    var priorKey = SuggestionFormatter.findingKey(prior.file(), prior.line(), prior.title());
    if (!fixes.resolvedNow().contains(priorKey)) {
      return false;
    }
    var quoted = quotedCode(finding.suggestionOld());
    var priorQuoted = quotedCode(prior.suggestionOld());
    if (!priorQuoted.isEmpty() && (quoted.contains(priorQuoted) || priorQuoted.contains(quoted))) {
      return false;
    }
    var diff = fixes.lineResolver();
    return !diff.quotesOnlyUnchangedLines(finding.file(), finding.suggestionOld(), finding.line())
        && !diff.quotesOnlyLinesUnchangedSince(
            priorRound, finding.file(), finding.suggestionOld(), finding.line());
  }

  /** {@code quote} with its whitespace runs collapsed, so a re-indented quote is the same code. */
  private static String quotedCode(String quote) {
    return quote == null ? "" : WHITESPACE_RUN.matcher(quote.strip()).replaceAll(" ");
  }

  private static final Pattern WHITESPACE_RUN = Pattern.compile("\\s++");

  /**
   * How many distinct findings on one anchor a maintainer must have dispositioned before a further
   * lower-confidence finding on that same anchor stops being raised (#726).
   *
   * <p>Two, not one: the first decline settles one hypothesis, and a second look at the same lines
   * is ordinary review. It is the third and later ones that stop being review and start being a
   * fresh roll of the dice — the observed run was five rounds over essentially unchanged code, each
   * minting a brand-new lower-confidence item on the same ~30 lines, each contradicting the last,
   * and each costing the maintainer a manual disposition.
   */
  static final int LITIGATED_ANCHOR_LIMIT = 2;

  /**
   * Deterministic convergence for an anchor the maintainer has already litigated: withholds a new
   * <em>lower-confidence</em> finding whose location has already carried {@link
   * #LITIGATED_ANCHOR_LIMIT} distinct maintainer-dispositioned findings on this pull request
   * (#726).
   *
   * <p>{@link #dropRepliedDuplicates} already stops a prior finding from being re-raised, but it
   * matches on the defect: a new title with a new premise on the same lines is not the same
   * finding, so it passes. That is exactly what re-review of an unchanged diff produces — each
   * round invents a novel speculative hypothesis against the same lines, previous-findings tracking
   * never converges because nothing is repeated, and the maintainer disposes of a new item every
   * round. This pass matches on the <em>anchor</em> instead, which is the thing the rounds actually
   * have in common.
   *
   * <p>Three properties keep it from suppressing real review:
   *
   * <ul>
   *   <li>only findings that never post inline are eligible — {@link Finding#postsInline} routes
   *       low-confidence findings below high risk to the summary's "Things to double-check", and
   *       that is the whole reported class. A high-confidence finding, and any critical/high-risk
   *       one, is untouched however often its anchor has been argued over;
   *   <li>the count is of <em>distinct</em> dispositioned findings ({@link #isSameFinding}), so one
   *       finding carried across rounds cannot reach the limit on its own;
   *   <li>a disposition means a maintainer acted — a reply on the finding's thread, or an {@code
   *       @thrillhousebot resolved} or {@code declined} comment naming it on the PR conversation,
   *       which are the only hatches a threadless finding has (#548, #709). The bot's own rounds
   *       never raise the count.
   * </ul>
   *
   * <p>The trade it accepts: if the code under a twice-litigated anchor genuinely changes, a new
   * lower-confidence observation there is withheld too. That is the cheap direction — the same
   * defect surfacing at high confidence or at critical/high risk is exempt, and the withheld class
   * is by construction the one the review already declines to put on the diff.
   *
   * @param priorRounds every completed prior round's parsed response, newest first
   */
  static ReviewResponse withoutPreviouslyLitigated(
      ReviewResponse response,
      List<ReviewResponse> priorRounds,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      ConversationComments conversation,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    if (response.findings().isEmpty() || (priorRounds != null && priorRounds.isEmpty())) {
      return response;
    }
    var dispositioned =
        distinct(
            dispositionedFindings(priorRounds, inlineComments, conversation, botIdentity, writers));
    if (dispositioned.isEmpty()) {
      return response;
    }
    var kept = new ArrayList<ReviewResponse.Finding>();
    var withheld = false;
    for (ReviewResponse.Finding finding : response.findings()) {
      var litigated =
          Finding.fromAiResponse(finding).postsInline() ? 0 : litigating(finding, dispositioned);
      if (litigated < LITIGATED_ANCHOR_LIMIT) {
        kept.add(finding);
        continue;
      }
      withheld = true;
      Log.infof(
          "Withholding lower-confidence finding '%s' (%s:%d) — %d finding(s) on that anchor were"
              + " already dispositioned by a maintainer on this pull request",
          LogSafe.oneLine(finding.title()),
          LogSafe.oneLine(finding.file()),
          finding.line(),
          litigated);
    }
    if (!withheld) {
      return response;
    }
    return ReviewResponse.builder()
        .findings(kept)
        .previousFindingsStatus(response.previousFindingsStatus())
        .summary(FindingVerificationService.recount(response.summary(), kept))
        .build();
  }

  /**
   * Every prior finding a maintainer answered on its thread, or cleared or declined from the PR
   * conversation. Rounds carry no nulls ({@code ReviewContext} copies its list), so none is
   * filtered here.
   */
  private static List<ReviewResponse.Finding> dispositionedFindings(
      List<ReviewResponse> priorRounds,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      ConversationComments conversation,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    if (priorRounds == null) {
      return List.of();
    }
    var dispositioned = new ArrayList<ReviewResponse.Finding>();
    var directives = maintainerDeclines(conversation.all(), botIdentity, writers);
    var shared = sharedAcrossRounds(priorRounds);
    for (var round = 0; round < priorRounds.size(); round++) {
      for (var prior : priorRounds.get(round).findings()) {
        if (answeredRootComment(prior, inlineComments, botIdentity, writers) != null
            || (conversationMayName(prior, shared)
                && dispositionedInConversation(
                    prior,
                    conversation.since(round, prior).after(),
                    directives,
                    botIdentity,
                    writers))) {
          dispositioned.add(prior);
        }
      }
    }
    return dispositioned;
  }

  /**
   * How many <em>distinct</em> dispositioned findings share {@code finding}'s anchor. A prior the
   * count already covers by {@link #isSameFinding} is the same defect argued once, however many
   * rounds carried it, so it is counted once.
   */
  private static int litigating(
      ReviewResponse.Finding finding, List<ReviewResponse.Finding> distinctDispositioned) {
    var count = 0;
    for (var prior : distinctDispositioned) {
      if (sameAnchor(finding, prior)) {
        count++;
      }
    }
    return count;
  }

  /**
   * {@code dispositioned} with findings that are the same defect collapsed to one, so a defect the
   * maintainer dispositioned once and the model then re-raised across rounds counts once toward the
   * limit rather than once per round.
   *
   * <p>Collapsed here, once per call, rather than inside {@link #litigating}: that runs per finding
   * in the response, and folding the same list again for each of them repeated the whole comparison
   * for no new answer. {@link #isSameFinding} already requires the same file and a line within
   * tolerance, so collapsing across the list and collapsing within one anchor give the same groups.
   */
  private static List<ReviewResponse.Finding> distinct(List<ReviewResponse.Finding> dispositioned) {
    return dispositioned.stream()
        .collect(
            () -> new ArrayList<ReviewResponse.Finding>(dispositioned.size()),
            (distinct, prior) -> {
              if (distinct.stream().noneMatch(seen -> isSameFinding(prior, seen))) {
                distinct.add(prior);
              }
            },
            ArrayList::addAll);
  }

  /** Whether two findings sit at the same location, within the drift a revision may introduce. */
  private static boolean sameAnchor(ReviewResponse.Finding finding, ReviewResponse.Finding prior) {
    return FilePaths.same(finding.file(), prior.file())
        && Math.abs(finding.line() - prior.line()) <= DUPLICATE_LINE_TOLERANCE;
  }

  /**
   * Whether two findings raised in different rounds argue the same defect: the same file, and
   * either the same anchor with a similar title or enough shared content to be one claim reworded.
   *
   * <p>Package-private so {@link VerifierRejectionMemory} recalls a rejection by the rule the
   * follow-up passes already recognize a re-raise by (#711). A claim that comes back only because
   * the model worded it differently is the same claim, and a second recognizer would let the two
   * passes disagree about that.
   *
   * <p>Two titles that name different identifiers, or defect classes that conflict, are two defects
   * whatever their text shares (#1319): two rows of one configuration table quote the same columns
   * and loader, so their content overlaps although each row is its own key.
   */
  static boolean isSameFinding(ReviewResponse.Finding finding, ReviewResponse.Finding prior) {
    if (finding.file() == null || !FilePaths.same(finding.file(), prior.file())) {
      return false;
    }
    if (DefectIdentity.namesDifferentIdentifiers(finding.title(), prior.title())
        || DefectIdentity.classesConflict(finding.title(), prior.title())) {
      return false;
    }
    return similarTitleNearby(finding, prior)
        || FindingDeduplicator.contentOverlap(finding, prior)
            >= FindingDeduplicator.CONTENT_OVERLAP_THRESHOLD;
  }

  /** Similar titles within {@link #DUPLICATE_LINE_TOLERANCE} lines. */
  private static boolean similarTitleNearby(
      ReviewResponse.Finding finding, ReviewResponse.Finding prior) {
    return Math.abs(finding.line() - prior.line()) <= DUPLICATE_LINE_TOLERANCE
        && FindingDeduplicator.titleSimilarity(finding.title(), prior.title())
            >= FindingDeduplicator.TITLE_SIMILARITY_THRESHOLD;
  }

  /**
   * A maintainer reply that may clear an approve hold, drop a re-raised finding, or overrule a
   * decline: a non-bot reply whose author holds write access to the repository.
   *
   * <p>Write access is what GitHub's collaborator-permission answer says, resolved once per review
   * into {@code writers} ({@link VerifiedWriters}). A reply's {@code author_association} is only
   * the first check: {@code OWNER}/{@code MEMBER}/{@code COLLABORATOR} can carry write access, and
   * a {@code MEMBER} or {@code COLLABORATOR} can also hold read or triage access only, so the
   * association alone never makes a reply a maintainer decision. A fork-PR author's reply ({@code
   * CONTRIBUTOR}/{@code NONE}/…), or one from an author whose access was not confirmed, must not
   * clear the backstop, delete a finding, or drive an override; it renders as context in the prompt
   * only.
   */
  private static boolean hasHumanReply(
      Long rootId,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    return inlineComments.stream()
        .anyMatch(
            c ->
                rootId.equals(c.inReplyToId())
                    && c.user() != null
                    && !botIdentity.matches(c.user().login())
                    && writers.isWriter(c.user().login(), c.authorAssociation()));
  }

  /**
   * Compiled clear directives, one per {@link BotIdentity}. A deployment has exactly one identity,
   * so this holds a single entry in production; caching it here keeps the pattern compiled once per
   * config rather than once per comment while letting the static directive predicates stay shared
   * with {@link MaintainerReplyService}.
   */
  private static final Map<BotIdentity, Pattern> CLEAR_DIRECTIVES = new ConcurrentHashMap<>();

  /** Compiled decline directives, cached per {@link BotIdentity} exactly as the clear ones are. */
  private static final Map<BotIdentity, Pattern> DECLINE_DIRECTIVES = new ConcurrentHashMap<>();

  /** Compiled clear+decline directives, cached per {@link BotIdentity}. */
  private static final Map<BotIdentity, Pattern> CONVERSATION_DIRECTIVES =
      new ConcurrentHashMap<>();

  /** The word that makes a mention the clearing directive ({@link #clearDirective}). */
  static final String CLEAR_WORD = "resolved";

  /** The word that makes a mention the decline directive ({@link #declineDirective}). */
  static final String DECLINE_WORD = "declined";

  /**
   * The directive a maintainer writes in a PR conversation comment to clear findings the review
   * threads cannot reach. Mirrors the {@code @thrillhousebot <word>} mention form every other
   * command uses, but deliberately spells the word {@code resolved} rather than {@code resolve}, so
   * it is not the existing {@code /resolve} command (which resolves GitHub review threads) under a
   * second name — {@code TriggerDetector}'s {@code resolve} pattern ends in a word boundary and
   * therefore does not fire on {@code resolved}.
   *
   * <p>The mention names come from the configured bot logins ({@link BotIdentity#mentionNames}),
   * not a hardcoded slug, so an install whose GitHub App runs under a different login still
   * recognizes its maintainers' directives (#679). Each name is {@link Pattern#quote}d — a login is
   * data, never regex. The leading anchor requires the {@code @} to open the comment or follow a
   * non-word character, the way a GitHub mention is written — an email address's local part
   * ("root@thrillhousebot resolved …") never mentions the bot and must not clear anything.
   *
   * <p>The separator admits Unicode space separators ({@code \p{Zs}}) alongside {@code \s}: pasted
   * text carries non-breaking spaces, and a directive is a directive whichever space the maintainer
   * pasted. The interrogative guard additionally skips format characters ({@code \p{Cf}}): a
   * zero-width character smuggled before the {@code ?} must not turn a question into a clearing
   * order — the same over-clear direction the locator guards already refuse (#654). The asymmetry
   * is deliberate: a format character <em>inside the separator</em> still fails the match, which
   * merely holds the finding — the safe direction.
   *
   * <p>The trailing lookahead rejects the interrogative: a word boundary holds before {@code ?}, so
   * "@thrillhousebot resolved? `src/A.java:10` — SQL injection" — a maintainer <em>asking</em>
   * whether a finding was fixed, while quoting it well enough to name it — otherwise parses as an
   * instruction and closes the very finding the question is about. Asking is not deciding, and this
   * is the over-clear direction, so a token immediately followed by a question mark (whitespace
   * aside) is not a directive. The lookahead cannot skip past the naming, so a genuine directive
   * that happens to end in a question ("…— fixed in abc123, ok?") still counts.
   */
  private static Pattern clearDirective(BotIdentity botIdentity) {
    return CLEAR_DIRECTIVES.computeIfAbsent(
        botIdentity, identity -> directive(identity, CLEAR_WORD));
  }

  /**
   * The directive a maintainer writes in a PR conversation comment to <em>decline</em> a finding
   * the review threads cannot reach, with the reason on the lines that follow (#709). It is the
   * clearing directive's sibling — the same mention, the same anchoring, the same interrogative
   * guard — under a different word, so the two read as the two decisions they are: {@code resolved}
   * closes a finding with no re-check, {@code declined} records it justified and hands its reason
   * to the same re-check a reply on a thread gets ({@link #recheckDeclines}). {@code declined}
   * rather than {@code decline} for the reason {@code resolved} is not {@code resolve}: it is a
   * statement about the finding, not a command to run, and no slash command spells it.
   */
  private static Pattern declineDirective(BotIdentity botIdentity) {
    return DECLINE_DIRECTIVES.computeIfAbsent(
        botIdentity, identity -> directive(identity, DECLINE_WORD));
  }

  private static Pattern conversationDirective(BotIdentity botIdentity) {
    return CONVERSATION_DIRECTIVES.computeIfAbsent(
        botIdentity, identity -> directive(identity, "(" + CLEAR_WORD + "|" + DECLINE_WORD + ")"));
  }

  /** The directive pattern for one bot identity and one directive word; see the two callers. */
  private static Pattern directive(BotIdentity identity, String word) {
    return Pattern.compile(
        mention(identity) + "[\\s\\p{Zs}]+" + word + "\\b(?![\\s\\p{Zs}\\p{Cf}]*\\?)",
        Pattern.CASE_INSENSITIVE);
  }

  /** A mention of the bot under one of its names, as a pattern. */
  private static String mention(BotIdentity identity) {
    return "(?:^|[^\\w@])@(?:"
        + identity.mentionNames().stream().map(Pattern::quote).collect(Collectors.joining("|"))
        + ")";
  }

  /** Fenced code blocks, dropped before a conversation comment is read as a directive. */
  private static final Pattern FENCED_CODE = Pattern.compile("(?s)```.*?```|~~~.*?~~~");

  /** Markdown blockquote lines — what GitHub's "Quote reply" produces. */
  private static final Pattern BLOCKQUOTE_LINE = Pattern.compile("(?m)^[ \\t]*>.*$");

  /**
   * Inline code spans, dropped only when looking for the directive token itself. The delimiter is
   * {@code `+} rather than a single backtick so the double-backtick form documentation uses to show
   * a span that itself contains a backtick is recognized too.
   */
  private static final Pattern INLINE_CODE = Pattern.compile("`+[^`\\n]*`+");

  /**
   * Note recorded on a finding a maintainer cleared from the PR conversation. Renders the bot's
   * configured mention name so the note describes a comment the install's maintainers can actually
   * have written.
   */
  static String conversationClearedNote(BotIdentity botIdentity) {
    return "Cleared by a maintainer's @"
        + botIdentity.primaryMention()
        + " resolved comment on the PR conversation.";
  }

  /**
   * Note recorded on a finding a maintainer declined from the PR conversation and whose reason the
   * re-check did not contradict — the conversation counterpart of the model's own {@code justified}
   * note for a decline on a thread.
   */
  static String conversationDeclinedNote(BotIdentity botIdentity) {
    return "Declined by a maintainer's @"
        + botIdentity.primaryMention()
        + " declined comment on the PR conversation.";
  }

  /**
   * Sentence appended to a contradiction note when the decline came from the PR conversation. The
   * note's own closing line says to reply again; a finding declined this way may have no thread to
   * reply on, so it names the reply that ends the re-check for it. The directive is in a code span,
   * as the bot's other hints are: the note is posted as prose ({@link MarkdownSafe#prose}), which
   * guards a bare {@code @} and leaves a code span as written, and the note before it is made ready
   * for one ({@link RebuttalContradiction#beforeACodeSpan}).
   */
  private static String conversationRecheckHint(BotIdentity botIdentity) {
    return " A second `@"
        + botIdentity.primaryMention()
        + " declined` comment naming this finding is that reply.";
  }

  /**
   * Whether {@code body} <em>uses</em> the clearing directive, as opposed to quoting it. Shared
   * with {@link MaintainerReplyService} so the conversational-reply path recognizes exactly the
   * text this analyzer acts on.
   *
   * <p>The token is looked for in {@link #directiveText}: outside blockquotes, code fences <em>and
   * inline code</em>. Explaining the feature to a colleague — "comment {@code `@thrillhousebot
   * resolved src/A.java:10 — the title`}" — is documentation, not a decision, and a rule that fired
   * on it would let the project's own docs close findings. Marking up the directive is the
   * universal way to show rather than issue a command, so it is the line drawn here.
   */
  static boolean isClearDirective(String body, BotIdentity botIdentity) {
    return body != null && clearDirective(botIdentity).matcher(directiveText(body)).find();
  }

  /**
   * Whether {@code body} <em>uses</em> the decline directive rather than quoting it — the same
   * reading as {@link #isClearDirective}, for the same reasons, over {@link #declineDirective}.
   */
  static boolean isDeclineDirective(String body, BotIdentity botIdentity) {
    return body != null && declineDirective(botIdentity).matcher(directiveText(body)).find();
  }

  /**
   * One use of the decline directive in a comment: the line(s) the directive itself spans, which is
   * where it names the finding, and the reason written below it.
   *
   * <p>The naming is confined to the directive's own line(s) and the reason to the lines that
   * follow, up to the next directive, for two reasons a whole-comment reading cannot serve. The
   * directive line names the finding by its title, and the title is the bot's own text about the
   * defect — "check-then-insert race", say — not the maintainer's premise, so it must never reach
   * {@link RebuttalContradiction} as the reason, or a finding argues against itself. And one
   * comment may decline several findings, each with its own reason: a reason read as "the whole
   * comment minus the directive lines" would hand finding A's re-check the claim made for finding
   * B, and a contradiction in B's reason would re-open A. Quoted blocks and inline code are not
   * dropped from the reason: the re-check strips them itself, in the same way it strips them from a
   * reply on a thread, so the two paths read one text.
   *
   * @param naming the directive's own line(s) as {@link #namingText}, matched against the finding
   * @param reason the lines below the directive up to the next one, stripped; empty when none
   */
  record ConversationDecline(String naming, String reason) {}

  private record DirectiveSpan(boolean clear, int firstLine, int wordLine, int lastLine, int at) {}

  /**
   * All {@code resolved} and {@code declined} directives in one PR conversation comment. Each
   * {@code declined} directive owns only its own naming lines and the reason lines up to the next
   * directive. A comment with only {@code resolved} directives reads the whole body; in a mixed
   * comment, {@code resolved} reads everything except the {@code declined} directives' own naming
   * and reason lines ({@link #withoutDeclines}), so findings listed above a {@code resolved}
   * mention still clear while declined findings and reasons stay out. When the same finding is
   * named by both verbs in one comment, {@code declined} wins so a decline cannot be skipped by
   * {@code resolved} without its re-check.
   */
  record ConversationDirectives(List<String> clears, List<ConversationDecline> declines) {

    ConversationDirectives {
      clears = List.copyOf(clears);
      declines = List.copyOf(declines);
    }

    static ConversationDirectives of(String body, BotIdentity botIdentity) {
      if (body == null) {
        return new ConversationDirectives(List.of(), List.of());
      }
      var text = withoutMentionGuard(body);
      var lines = List.of(text.split("\n", -1));
      var lineStarts = lineStarts(text);
      var spans = directiveSpans(text, lines, lineStarts, botIdentity);
      boolean hasClear = false;
      var declines = new ArrayList<ConversationDecline>();
      for (var i = 0; i < spans.size(); i++) {
        var span = spans.get(i);
        if (span.clear()) {
          hasClear = true;
        } else {
          declines.add(
              new ConversationDecline(
                  namingText(ownNaming(text, lineStarts, spans, i)),
                  linesBelow(lines, spans, i).strip()));
        }
      }
      List<String> clears =
          !hasClear
              ? List.of()
              : List.of(
                  namingText(declines.isEmpty() ? text : withoutDeclines(text, lineStarts, spans)));
      return new ConversationDirectives(clears, declines);
    }

    boolean clears(String file, int line, String anchor) {
      return clears(Locator.of(file, line), anchor);
    }

    boolean clears(Locator locator, String anchor) {
      return !declines(locator, anchor)
          && clears.stream().anyMatch(naming -> namesFinding(naming, locator, anchor));
    }

    boolean declines(String file, int line, String anchor) {
      return declines(Locator.of(file, line), anchor);
    }

    boolean declines(Locator locator, String anchor) {
      return declines.stream().anyMatch(decline -> namesFinding(decline.naming(), locator, anchor));
    }

    boolean namesPathAndLine(Locator locator, String anchor) {
      return clears.stream()
              .anyMatch(naming -> FollowUpAnalyzer.namesPathAndLine(naming, locator, anchor))
          || declines.stream()
              .anyMatch(
                  decline -> FollowUpAnalyzer.namesPathAndLine(decline.naming(), locator, anchor));
    }
  }

  /** Where each directive of {@code text} stands, in order. */
  private static List<DirectiveSpan> directiveSpans(
      String text, List<String> lines, int[] lineStarts, BotIdentity botIdentity) {
    var masked = quotedTextBlanked(text);
    var spans = new ArrayList<DirectiveSpan>();
    var matches = conversationDirective(botIdentity).matcher(masked);
    while (matches.find()) {
      // The match opens on the character before the '@' (or at the start of the text), which for
      // a directive that begins a line is the previous line's feed; the directive's first line is
      // the mention's own.
      var at = masked.indexOf('@', matches.start());
      var clear = CLEAR_WORD.equalsIgnoreCase(matches.group(1));
      spans.add(
          new DirectiveSpan(
              clear,
              lineAt(lineStarts, at),
              lineAt(lineStarts, matches.end() - 1),
              namingLine(text, lines, lineStarts, matches.end()),
              at));
    }
    return spans;
  }

  /**
   * The line that stands for the reason in the directives the bot shows ({@link
   * DirectiveFeedback}). Pasted as it is, it gives none, so the decline counts as a bare one.
   */
  static final String REASON_PLACEHOLDER = "<why this is not a problem>";

  /** The lines between directive {@code i} and the next one, a {@link #REASON_PLACEHOLDER} out. */
  private static String linesBelow(List<String> lines, List<DirectiveSpan> spans, int i) {
    var afterLast = spans.get(i).lastLine() + 1;
    // Two directives on one line share it: the second opens where the first's line ends.
    var next =
        i + 1 < spans.size() ? Math.max(afterLast, spans.get(i + 1).firstLine()) : lines.size();
    return lines.subList(afterLast, next).stream()
        .filter(line -> !REASON_PLACEHOLDER.equals(line.strip()))
        .collect(Collectors.joining("\n"));
  }

  /**
   * One directive of a conversation comment as its acknowledgement answers it ({@link
   * DirectiveFeedback}): which one, and where it may name a finding. It decides nothing; what a
   * comment clears or declines is read from {@link ConversationDirectives} alone.
   *
   * @param word {@code resolved} or {@code declined}
   * @param read whether it is a directive; {@code false} for a line that opens with the word and
   *     goes on with a {@code path:line}, as a directive would, but not right after the mention
   * @param naming its own line(s) as {@link #namingText}
   * @param wrapped a {@code ?}-ending line wrapped below a bare {@code resolved}, as {@link
   *     #namingText}, checked ahead of {@code others} only when it names a finding on record; empty
   *     otherwise
   * @param others the lines below it up to the next directive: for {@code declined} its reason, for
   *     {@code resolved} more lines it names findings on, which for the comment's first one are
   *     also those above every directive
   */
  record DirectiveUse(String word, boolean read, String naming, String wrapped, String others) {}

  /**
   * Every directive in {@code body}, or, in a comment with none, the lines meant as one that no
   * review reads as one ({@link #listUnderMention}).
   */
  static List<DirectiveUse> directiveUses(String body, BotIdentity botIdentity) {
    var text = withoutMentionGuard(body);
    var lines = List.of(text.split("\n", -1));
    var lineStarts = lineStarts(text);
    var spans = directiveSpans(text, lines, lineStarts, botIdentity);
    if (spans.isEmpty()) {
      return listUnderMention(text, botIdentity);
    }
    var written = blanked(text, List.of(FENCED_CODE, BLOCKQUOTE_LINE));
    var writtenLines = List.of(written.split("\n", -1));
    var above = String.join("\n", writtenLines.subList(0, spans.getFirst().firstLine()));
    var uses = new ArrayList<DirectiveUse>();
    for (var i = 0; i < spans.size(); i++) {
      var span = spans.get(i);
      var raw = ownNaming(written, lineStarts, spans, i);
      var below = linesBelow(writtenLines, spans, i);
      if (span.clear()) {
        // Only a question line wrapped after a bare resolved leaves naming, into wrapped, so
        // DirectiveFeedback.lineOf uses it ahead of others only when it names a finding on record
        // and skips unmatched questions while declarative wrapped lines stay in naming (#1924).
        // Fenced blocks and blockquotes are blanked over the whole comment before slicing so a
        // fence opening on the wrapped line cannot split across raw and below.
        var split = nthLineFeed(raw, span.wordLine() - span.firstLine() + 1);
        var naming = raw;
        var wrapped = "";
        if (split >= 0 && raw.substring(split + 1).stripTrailing().endsWith("?")) {
          naming = raw.substring(0, split);
          wrapped = MarkdownProse.withCodeSpans(raw.substring(split + 1)).strip();
        }
        uses.add(
            new DirectiveUse(
                CLEAR_WORD,
                true,
                MarkdownProse.withCodeSpans(naming),
                wrapped,
                MarkdownProse.withCodeSpans(above + "\n" + below)));
        above = "";
      } else {
        uses.add(
            new DirectiveUse(
                DECLINE_WORD,
                true,
                MarkdownProse.withCodeSpans(raw),
                "",
                MarkdownProse.withCodeSpans(below)));
      }
    }
    return uses;
  }

  /** Index of the {@code count}-th line feed in {@code text}, or -1 when there are fewer. */
  private static int nthLineFeed(String text, int count) {
    int pos = -1;
    for (var n = 0; n < count; n++) {
      pos = text.indexOf('\n', pos + 1);
      if (pos < 0) {
        return -1;
      }
    }
    return pos;
  }

  /**
   * The lines meant as directives under a mention that stands alone. Any other text of the author's
   * makes the comment a question for the model, and so does a line that ends in one; an indented
   * line below an item is part of the item.
   */
  private static List<DirectiveUse> listUnderMention(String text, BotIdentity botIdentity) {
    var mention =
        Pattern.compile(mention(botIdentity) + "\\b", Pattern.CASE_INSENSITIVE)
            .matcher(quotedTextBlanked(text));
    var written = blanked(text, List.of(FENCED_CODE, BLOCKQUOTE_LINE));
    if (!mention.find() || hasWords(written.substring(0, mention.start()))) {
      return List.of();
    }
    var uses = new ArrayList<DirectiveUse>();
    for (var line : written.substring(mention.end()).lines().toList()) {
      var item = unreadUse(line);
      uses.addAll(item);
      if (line.stripTrailing().endsWith("?")
          || (item.isEmpty()
              && hasWords(line)
              && (uses.isEmpty() || !Character.isWhitespace(line.charAt(0))))) {
        return List.of();
      }
    }
    return uses;
  }

  private static boolean hasWords(String text) {
    return text.codePoints().anyMatch(Character::isLetterOrDigit);
  }

  /**
   * A line that opens with a directive's word, whatever bullet, number, task box or punctuation
   * comes before it. One in backticks is documentation, as a marked up directive is.
   */
  private static final Pattern UNREAD_DIRECTIVE =
      Pattern.compile(
          "[^\\p{L}`]{0,16}(?:\\[x])?[^\\p{L}`]{0,4}"
              + "(resolved|declined)\\b[*_:,]{0,4}[\\s\\p{Zs}](.*)",
          Pattern.CASE_INSENSITIVE);

  /** {@code line} when it is meant as a directive: its word, then at once a {@link Place}. */
  private static List<DirectiveUse> unreadUse(String line) {
    var item = UNREAD_DIRECTIVE.matcher(line.stripTrailing());
    if (!item.matches()) {
      return List.of();
    }
    var named = namingText(item.group(2));
    var place = firstPlaceIn(named);
    return place.isEmpty() || hasWords(named.substring(0, place.get().start()))
        ? List.of()
        : List.of(
            new DirectiveUse(
                item.group(1).toLowerCase(Locale.ROOT), false, namingText(line.strip()), "", ""));
  }

  /**
   * A {@code path:line} as a comment writes it, whatever stands behind it.
   *
   * @param start where the text it is written in starts, a code span's opening backtick included
   */
  record Place(int start, String locator) {}

  /** A code span's content, or text with no blank and nothing that sets it off from a path. */
  private static final Pattern PLACE_TEXT = Pattern.compile("`([^`\\n]+)`|[^\\s\\p{Zs}`*\"'<>]+");

  /**
   * The first {@code path:line} in {@code namingText}, for telling a maintainer what was read where
   * no finding is. A web address, a host with its port and a time of day are none ({@link
   * #mayBeFile}). Never a naming: a finding is named by a {@link Locator} looked for in the text.
   */
  static Optional<Place> firstPlaceIn(String namingText) {
    var texts = PLACE_TEXT.matcher(namingText);
    while (texts.find()) {
      var text = texts.group(1) == null ? texts.group() : texts.group(1);
      var line = LINE_NUMBER.matcher(text);
      var path = line.find() ? text.substring(0, line.start()) : "";
      if (mayBeFile(path)) {
        boolean runsOn = line.end() < text.length() && continuesLocator(text, line.end());
        var from = OPENED.matcher(path).find() ? 1 : 0;
        return Optional.of(
            new Place(texts.start(), text.substring(from, runsOn ? text.length() : line.end())));
      }
    }
    return Optional.empty();
  }

  /**
   * Whether {@code path}, written before a line number, reads as a file and not as a host: it has a
   * directory, an extension or, as {@code Dockerfile} has, a capital.
   */
  private static boolean mayBeFile(String path) {
    return !path.contains("://")
        && !path.endsWith(":")
        && path.codePoints().anyMatch(Character::isLetter)
        && path.codePoints().anyMatch(c -> c == '/' || c == '.' || Character.isUpperCase(c));
  }

  private static final Pattern LINE_NUMBER = Pattern.compile(":\\d+");

  /** A path in brackets that do not close in it, as a sentence or a link sets it off. */
  private static final Pattern OPENED = Pattern.compile("^[(\\[][^)\\]]*$");

  /**
   * Every use of the decline directive in {@code body}, in order. The directive is located over the
   * body with its quoted text blanked in place ({@link #quotedTextBlanked}) rather than dropped, so
   * a match's offsets are offsets into the body itself and the lines it spans can be told from the
   * lines around it. A match may span two lines — the separator between the mention and the word
   * admits a line feed — and a directive may wrap once more after the word ({@link #namingLine});
   * every line it touches is the directive's, none of them the reason's, so the finding's title
   * cannot survive into the reason on a line break.
   */
  static List<ConversationDecline> conversationDeclines(String body, BotIdentity botIdentity) {
    return ConversationDirectives.of(body, botIdentity).declines();
  }

  /**
   * The last line of a directive whose word ends at {@code wordEnd}: the word's own line, or, when
   * nothing follows the word on it, the next line with text. A maintainer who wraps after the word
   * puts the {@code path:line} and title on that line, and it is the directive's — the naming is
   * read from it and the reason begins below it — the same way the line before the word is the
   * directive's when the wrap comes before it. Without this the wrapped naming fell into the
   * reason, the directive named nothing and did nothing, and the acknowledgement, which sees the
   * locator wherever it sits in the comment, had promised a decline the review then never applied.
   */
  private static int namingLine(String body, List<String> lines, int[] lineStarts, int wordEnd) {
    var lineEnd = body.indexOf('\n', wordEnd);
    var last = lineAt(lineStarts, wordEnd - 1);
    if (!body.substring(wordEnd, lineEnd < 0 ? body.length() : lineEnd).isBlank()) {
      return last;
    }
    var next = last + 1;
    while (next < lines.size() && lines.get(next).isBlank()) {
      next++;
    }
    return next < lines.size() ? next : last;
  }

  /** The 0-based line {@code index} falls on in {@code text}: the line feeds before it. */
  private static int lineAt(int[] lineStarts, int index) {
    var found = Arrays.binarySearch(lineStarts, index);
    return found >= 0 ? found : -found - 2;
  }

  /**
   * {@code text} with every {@code declined} directive's own naming and reason lines blanked in
   * place (line feeds kept), so {@code resolved} directives in a mixed comment read everything else
   * — including findings listed above the {@code resolved} mention — without ever reading a {@code
   * declined} directive's finding or reason.
   */
  private static String withoutDeclines(String text, int[] lineStarts, List<DirectiveSpan> spans) {
    var kept = new StringBuilder(text);
    for (var i = 0; i < spans.size(); i++) {
      var span = spans.get(i);
      if (span.clear()) {
        continue;
      }
      var start =
          i > 0 && spans.get(i - 1).lastLine() == span.firstLine()
              ? span.at()
              : lineStarts[span.firstLine()];
      int end;
      if (i + 1 < spans.size()) {
        var next = spans.get(i + 1);
        // namingLine stops at or before next.firstLine(); <= and Math.max keep the slice valid
        // locally without inspecting namingLine.
        var boundary =
            next.firstLine() <= span.lastLine() ? next.at() : lineStarts[next.firstLine()] - 1;
        end = Math.max(start, boundary);
      } else {
        end = text.length();
      }
      for (var pos = start; pos < end; pos++) {
        if (kept.charAt(pos) != '\n') {
          kept.setCharAt(pos, ' ');
        }
      }
    }
    return kept.toString();
  }

  /**
   * The naming text of directive {@code i}: the lines its span covers, clipped to its own part of a
   * line it shares with a neighbouring directive. Without the clip, two directives on one line were
   * each named by the whole line, so each carried the other's locator and title, every finding on
   * the line collected two reasons, and two reasons read as the maintainer's second answer — the
   * re-check was skipped for a finding declined once (#823 review).
   */
  private static String ownNaming(String body, int[] lineStarts, List<DirectiveSpan> spans, int i) {
    var span = spans.get(i);
    var first = span.firstLine();
    var last = span.lastLine();
    var start = lineStarts[first];
    var end = last + 1 < lineStarts.length ? lineStarts[last + 1] - 1 : body.length();
    var clipped = false;
    if (i > 0 && spans.get(i - 1).lastLine() == first) {
      start = span.at();
      clipped = true;
    }
    if (i + 1 < spans.size() && spans.get(i + 1).firstLine() == last) {
      end = spans.get(i + 1).at();
      clipped = true;
    }
    var naming = body.substring(start, end);
    return clipped ? naming.strip() : naming;
  }

  /**
   * The offset each line of {@code text} starts at, in order. Built once per comment so {@link
   * #lineAt} is a binary search: counting line feeds from the start of the body for every directive
   * made a comment dense with directives quadratic in its length, and a maintainer's comment is not
   * bounded by the diff (#823 review).
   */
  private static int[] lineStarts(String text) {
    var starts = new ArrayList<Integer>();
    starts.add(0);
    for (var i = 0; i < text.length(); i++) {
      if (text.charAt(i) == '\n') {
        starts.add(i + 1);
      }
    }
    return starts.stream().mapToInt(Integer::intValue).toArray();
  }

  /**
   * {@code body} with fenced code, blockquote lines and inline code spans overwritten by spaces,
   * one per character, line feeds kept — preserving offsets into the mention-guard-stripped text
   * shared with {@link #directiveText} and {@link ConversationDirectives#of}. The three passes run
   * in order, each over the text the previous one blanked.
   */
  private static String quotedTextBlanked(String body) {
    return blanked(body, List.of(FENCED_CODE, BLOCKQUOTE_LINE, INLINE_CODE));
  }

  private static String blanked(String body, List<Pattern> quotedText) {
    var masked = new StringBuilder(body);
    for (var quoted : quotedText) {
      var found = quoted.matcher(masked.toString());
      while (found.find()) {
        for (var i = found.start(); i < found.end(); i++) {
          if (masked.charAt(i) != '\n') {
            masked.setCharAt(i, ' ');
          }
        }
      }
    }
    return masked.toString();
  }

  /**
   * The shape every locator has — a path, a colon, a line number. Only ever used to prove a
   * <em>negative</em>; see {@link #namesALocator}.
   *
   * <p>Written as a lookbehind rather than the obvious {@code \S+:\d+}, which is the same predicate
   * but quadratic on this input. {@code :} is itself a {@code \S}, so in the obvious form every
   * colon gives the engine another way to split the same prefix and the body — arbitrary text from
   * a PR comment — drives the backtracking. The two forms accept exactly the same strings: {@code
   * \S+:\d+} matches iff some colon has a non-space character before it and a digit after it, which
   * is what this states directly, with no quantifier to backtrack over.
   */
  static final Pattern LOCATOR_SHAPE = Pattern.compile("(?<=\\S):\\d");

  /**
   * How much horizontal space may sit either side of a range's separator before the text stops
   * reading as one range. A separator is spaced off its operands by a character or two at most; a
   * longer run is two separate thoughts, and the bound keeps the scan over untrusted comment prose
   * linear.
   */
  private static final int MAX_RANGE_SPACING = 16;

  /**
   * Whether {@code body} names anything locator-shaped at all. This is a <em>necessary</em>
   * condition of {@link #clearedInConversation}, never a sufficient one: clearing a finding
   * requires its exact {@code path:line}, so a comment carrying no {@code path:line} token
   * whatsoever provably clears nothing, while one that carries such a token may still match no
   * finding.
   *
   * <p>That asymmetry is the whole point. {@link MaintainerReplyService} answers a directive before
   * any review has run, with no prior round loaded and no findings to match against — it cannot
   * decide whether a clear will happen, and guessing would be worse than silence. It can, however,
   * state the one thing derivable from the comment alone: that a directive naming no locator will
   * clear nothing, so a maintainer who wrote the directive but forgot (or mistyped away) the
   * locator is told immediately rather than after the next review quietly changes nothing.
   *
   * <p>"Locator-shaped" has to mean the same thing here as it does at clearing time. Shape alone —
   * any {@code :<digit>} anywhere — counts {@code src/A.java:1-3} as a naming, and {@link
   * #namesLocator} then refuses to clear it, so the maintainer is promised a closure that never
   * comes. That is the promise-without-delivery this service exists to avoid, arrived at from the
   * other side, so the guards {@link #continuesLocator} and {@link #startsSpacedRange} apply here
   * too: a body names a locator when at least one locator-shaped token in it is whole.
   */
  static boolean namesALocator(String body) {
    return strongestNaming(body) == LocatorNaming.WHOLE;
  }

  /**
   * Whether the strongest locator-shaped naming in {@code body} is an ambiguous spaced range — the
   * one rejection an ack cannot stand behind. The documented {@code path:line — <title>} form with
   * a digit-leading title is spelled exactly like a spaced range, and telling them apart takes the
   * finding set, which the reply path does not have (#548): the clearing path resolves the
   * ambiguity by matching the text after the separator against the finding's own title ({@link
   * #separatorLeadsOwnContent}), so the ack for this shape must name the ambiguity rather than
   * claim no finding was named (#653).
   */
  static boolean namesOnlyAmbiguousRanges(String body) {
    return strongestNaming(body) == LocatorNaming.AMBIGUOUS_RANGE;
  }

  /** What {@link #namesALocator} and {@link #namesOnlyAmbiguousRanges} tell apart. */
  private enum LocatorNaming {
    WHOLE,
    AMBIGUOUS_RANGE,
    NONE
  }

  private static LocatorNaming strongestNaming(String body) {
    if (body == null) {
      return LocatorNaming.NONE;
    }
    var text = namingText(body);
    var shapes = LOCATOR_SHAPE.matcher(text);
    var strongest = LocatorNaming.NONE;
    while (shapes.find()) {
      // The match starts at the ':'; the line number is the digit run after it. ASCII only, to
      // match the shape pattern's own \d and the clearing side: Character.isDigit accepts the
      // full-width digits, which continuesLocator reads as continuing the token rather than as the
      // line number, and a locator the two sides parse differently is one they disagree about.
      var after = shapes.start() + 1;
      while (after < text.length() && text.charAt(after) >= '0' && text.charAt(after) <= '9') {
        after++;
      }
      if (after >= text.length() || !continuesLocator(text, after)) {
        if (after < text.length() && startsSpacedRange(text, after)) {
          strongest = LocatorNaming.AMBIGUOUS_RANGE;
        } else {
          return LocatorNaming.WHOLE;
        }
      }
    }
    return strongest;
  }

  /**
   * The comment body with quoted <em>blocks</em> removed: fenced code and blockquote lines.
   * Dropping blockquotes is what keeps GitHub's "Quote reply" from clearing findings — quoting the
   * summary's "Things to double-check" list reproduces every row verbatim, and matching inside it
   * would clear findings the maintainer never named.
   *
   * <p>Inline code is deliberately <em>kept</em> here: the summary prints each finding's locator as
   * {@code `path:line`}, so a maintainer who copies the row must still be naming the finding. This
   * is the text the locator and content are matched against, never the directive token.
   */
  private static String namingText(String body) {
    // A name the bot posted as a code element (MarkdownSafe.codeSpan, a name holding a "|") reads
    // as the span it stands for when copied from the comment's source.
    return MarkdownProse.withCodeSpans(unquoted(body));
  }

  /**
   * Removes the zero-width space the bot posts after {@code @} ({@link MarkdownSafe}) so a mention
   * or title copied from the rendered page reads like the raw text.
   */
  private static String withoutMentionGuard(String body) {
    return body.replace("@\u200B", "@");
  }

  /**
   * {@code body} without fenced code and blockquote lines, with the mention guard a title copied
   * from the rendered page carries taken off. A code element stays as written: decoded, its
   * references could spell a directive the maintainer only quoted.
   */
  private static String unquoted(String body) {
    return withoutMentionGuard(
        BLOCKQUOTE_LINE.matcher(FENCED_CODE.matcher(body).replaceAll(" ")).replaceAll(" "));
  }

  /**
   * The text the directive token must appear in: {@link #withoutMentionGuard} with fenced code,
   * blockquote lines and inline code spans blanked in place ({@link #quotedTextBlanked}), and no
   * code element read back, so a directive quoted inside one stays a quote. Shared between {@link
   * #isClearDirective}, {@link #isDeclineDirective} and {@link ConversationDirectives#of} so
   * recognizing and parsing read the exact same text.
   */
  private static String directiveText(String body) {
    return quotedTextBlanked(withoutMentionGuard(body));
  }

  /**
   * Whether a maintainer cleared this finding from the PR conversation — the escape hatch for a
   * finding that has no review thread to reply on, because {@link Finding#postsInline} routed it to
   * the summary's "Things to double-check" instead of the diff (#548). Without it a low-confidence
   * finding held by the backstop could never be closed by any maintainer action: the reply hatch
   * (#133/#142) needs a thread, and there is none.
   *
   * <p>Over-clearing is the dangerous direction, so every leg below must hold and any one missing
   * leaves the finding held:
   *
   * <ul>
   *   <li>the comment is a human's, not the bot's — the bot's own summary lists every finding
   *       verbatim, so reading it back would clear the whole round;
   *   <li>its author holds write access ({@link VerifiedWriters#isWriter}) — the same prefilter the
   *       review-thread hatch applies, so a drive-by commenter on a public repo cannot clear a
   *       hold;
   *   <li>it <em>uses</em> the {@link #clearDirective} rather than quoting it ({@link
   *       #isClearDirective}: outside blockquotes, fences and inline code) — an ordinary comment
   *       that merely discusses a finding is engagement, not a decision, and a comment that shows
   *       the directive marked up is documentation, not an instruction;
   *   <li>it names <em>this</em> finding by BOTH its printed locator ({@code path:line}) and its
   *       own content (its title, or its description when it has no title) — the same
   *       content-anchoring the marked-thread hatch uses. A finding with neither title nor
   *       description matches nothing and stays held.
   * </ul>
   *
   * <p>Marker reuse cannot leak a clear across rounds: no {@code thrillhousebot:finding=N} marker
   * is read here at all, so a pasted marker names nothing. The locator is the finding's own
   * persisted {@code file}:{@code line} — the pair the summary printed for that round — so a
   * same-titled finding at another location is not named by it either.
   *
   * @param conversationComments the comments written since this copy of {@code finding} appeared on
   *     the pull request ({@link ConversationComments#since}); an older one is about an earlier
   *     copy
   */
  private static boolean clearedInConversation(
      ReviewResponse.Finding finding,
      List<GitHubCommentClient.IssueComment> conversationComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    if (!namedByClearDirective(finding, conversationComments, botIdentity, writers)) {
      return false;
    }
    Log.infof(
        "Clearing previous finding '%s' (%s) — a maintainer named it in an"
            + " @thrillhousebot resolved comment on the PR conversation",
        LogSafe.oneLine(finding.title()),
        // The locator is composed from the finding's own file, so it is model-supplied in the
        // same way the title is; the matching reads the unsanitized value (#764).
        LogSafe.oneLine(finding.file() + ":" + finding.line()));
    return true;
  }

  /** Whether a maintainer's resolved directive on the PR conversation names {@code finding}. */
  static boolean namedByClearDirective(
      ReviewResponse.Finding finding,
      List<GitHubCommentClient.IssueComment> conversationComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    if (conversationComments == null || conversationComments.isEmpty() || finding.file() == null) {
      return false;
    }
    String anchor = ownContentAnchor(finding);
    if (anchor == null) {
      return false;
    }
    var locator = Locator.of(finding.file(), finding.line());
    // The naming may sit in backticks (the shape the summary prints); only the directive token
    // may not — see isClearDirective.
    return conversationComments.stream()
        .anyMatch(
            comment ->
                isMaintainerConversationComment(comment, botIdentity, writers)
                    && ConversationDirectives.of(comment.body(), botIdentity)
                        .clears(locator, anchor));
  }

  /**
   * Every use of the decline directive by a maintainer on the PR conversation, in comment order —
   * the non-bot, confirmed-write-access authorship gate of {@link
   * #isMaintainerConversationComment}, the same one {@link #clearedInConversation} applies, because
   * naming a finding wrongly costs the same whichever decision follows (#709). Parsed once per pass
   * and handed to every per-finding match, since the parse depends on the comment and the bot
   * identity alone; parsing inside the per-finding loop repeated it once per finding held or
   * reported.
   */
  private static List<ConversationDecline> maintainerDeclines(
      List<GitHubCommentClient.IssueComment> conversationComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    if (conversationComments == null || conversationComments.isEmpty()) {
      return List.of();
    }
    var declines = new ArrayList<ConversationDecline>();
    for (var comment : conversationComments) {
      if (isMaintainerConversationComment(comment, botIdentity, writers)) {
        declines.addAll(conversationDeclines(comment.body(), botIdentity));
      }
    }
    return declines;
  }

  /**
   * The reasons a maintainer declined this finding with on the PR conversation: one entry per
   * directive in {@code directives} ({@link #maintainerDeclines}) that names the finding, in
   * comment order, each carrying the reason written below that directive. Empty when none does,
   * which is what every guard below yields.
   *
   * <p>A list rather than a flag because the count is the "one push-back, then defer" rule: {@link
   * #recheckDeclines} re-checks a lone decline's reason and defers to a second one, exactly as it
   * counts a thread's maintainer replies.
   */
  private static List<String> conversationDeclineReasons(
      ReviewResponse.Finding finding, List<ConversationDecline> directives) {
    return namingDeclines(finding, directives).stream().map(ConversationDecline::reason).toList();
  }

  /** The directives in {@code directives} that name {@code finding}, in comment order. */
  private static List<ConversationDecline> namingDeclines(
      ReviewResponse.Finding finding, List<ConversationDecline> directives) {
    if (directives.isEmpty() || finding.file() == null) {
      return List.of();
    }
    String anchor = ownContentAnchor(finding);
    if (anchor == null) {
      return List.of();
    }
    var locator = Locator.of(finding.file(), finding.line());
    return directives.stream()
        .filter(decline -> namesFinding(decline.naming(), locator, anchor))
        .toList();
  }

  /**
   * Whether a maintainer dispositioned this finding from the PR conversation by either directive. A
   * decline is as much a maintainer acting on the finding as a clear is, and for a finding with no
   * thread the two directives are the only actions there are (#709).
   *
   * @param conversationComments as {@link #clearedInConversation} takes them
   * @param directives the conversation's decline directives, parsed once by the caller
   */
  private static boolean dispositionedInConversation(
      ReviewResponse.Finding finding,
      List<GitHubCommentClient.IssueComment> conversationComments,
      List<ConversationDecline> directives,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    return clearedInConversation(finding, conversationComments, botIdentity, writers)
        || !conversationDeclineReasons(finding, directives).isEmpty();
  }

  /**
   * A finding's {@code path:line} as a comment read from GitHub holds it ({@link ReadBack}), in two
   * forms: as written, and as the bot posts it as a name ({@link MarkdownSafe#codeSpan}), without
   * the characters a posted name leaves out (an invisible character, a backtick, a run of blanks
   * made one). A comment copied from what the bot posted names the finding by the second; the two
   * are one form for every path that holds none of those characters. The comment that names it came
   * in with its runs of combining marks cut. {@link #namesLocator} and {@link #namesWholeLocator},
   * the two lookups of a locator in a comment's text, take one of these and nothing else, and the
   * only way to make one is {@link #of}, from the path and the line: no caller can hand them a
   * locator it joined itself. A locator that is only compared with another held value (a key in a
   * set) is not one of these and stays a plain string.
   *
   * <p>Two paths that differ only past the bound read as one here, so a directive naming one names
   * the other as well; a file path with a run of more than {@code CombiningMarks.MAX_RUN} marks is
   * the cost. Two findings with different paths or lines whose locators post as one name are named
   * by no conversation directive ({@link #sharedAcrossRounds}): a title is matched as a part of the
   * comment, so one title can be read inside the other's. Two findings with the same path and line
   * are one locator, and a directive names them.
   */
  static final class Locator {

    private final String asRead;
    private final String posted;

    private Locator(String asRead, String posted) {
      this.asRead = asRead;
      this.posted = posted;
    }

    static Locator of(String path, int line) {
      var written = path + ":" + line;
      // The line keeps the name visible, so codeSpan writes a span or a code element, and the
      // element reads back as a span of the same name.
      var span = MarkdownProse.withCodeSpans(MarkdownSafe.codeSpan(written));
      return new Locator(ReadBack.of(written), ReadBack.of(span.substring(1, span.length() - 1)));
    }

    /** The locator as written, with its runs of combining marks cut as a comment read back has. */
    String asRead() {
      return asRead;
    }

    /** The locator as the bot posts it for a reader to copy. */
    String posted() {
      return posted;
    }

    /** Each form a comment may name the finding by: as written, then as posted. */
    Stream<String> forms() {
      return Stream.of(asRead, posted).distinct();
    }
  }

  /**
   * The posted locators ({@link Locator#posted}) that two of {@code findings} with different paths
   * or lines share. A directive copied from what the bot posted for one of them reads the same for
   * the other, so neither is taken as named by a conversation directive: holding both is the safe
   * reading.
   */
  static Set<String> sharedPostedLocators(Stream<Locator> findings) {
    var written = new HashMap<String, Set<String>>();
    findings.forEach(
        locator ->
            written.computeIfAbsent(locator.posted(), k -> new HashSet<>()).add(locator.asRead()));
    return written.entrySet().stream()
        .filter(entry -> entry.getValue().size() > 1)
        .map(Map.Entry::getKey)
        .collect(Collectors.toSet());
  }

  /**
   * {@link #sharedPostedLocators} over every finding of {@code rounds}: what one directive is read
   * against in a round, by the model path for the previous round and by the backstop for the older
   * ones. A finding a round closed for an earlier one counts among them, since the round that
   * raised it may not be stored (#1437). An absent round raised nothing.
   */
  static Set<String> sharedAcrossRounds(List<ReviewResponse> rounds) {
    return sharedPostedLocators(
        rounds.stream()
            .filter(Objects::nonNull)
            .flatMap(r -> Stream.concat(raisedIn(r).stream(), r.closedEarlierRound().stream()))
            .toList());
  }

  /** {@link #sharedPostedLocators} over findings, those without a file left out. */
  private static Set<String> sharedPostedLocators(Collection<ReviewResponse.Finding> findings) {
    return sharedPostedLocators(
        findings.stream()
            .filter(finding -> finding.file() != null)
            .map(finding -> Locator.of(finding.file(), finding.line())));
  }

  /**
   * Whether a conversation directive may name {@code finding}: one whose posted locator no other
   * finding of the same set shares ({@link #sharedPostedLocators}).
   */
  private static boolean conversationMayName(ReviewResponse.Finding finding, Set<String> shared) {
    return shared.isEmpty()
        || !shared.contains(Locator.of(finding.file(), finding.line()).posted());
  }

  /**
   * The previous round's findings, which a status id points into, and the posted locators that two
   * findings a conversation directive is read against this round share ({@link
   * #sharedPostedLocators}).
   *
   * @param position the round's position among the prior rounds, newest first
   */
  public record PreviousRound(
      List<ReviewResponse.Finding> findings, Set<String> sharedNames, int position) {

    public PreviousRound {
      findings = findings == null ? List.of() : List.copyOf(findings);
      sharedNames = Set.copyOf(sharedNames);
    }

    /**
     * The previous round of {@code priorRounds} (newest first), with the names shared among all
     * their findings: a name the previous round and an older one post alike holds both, whichever
     * step reads the directive. An absent list is an empty one.
     */
    public static PreviousRound over(List<ReviewResponse> priorRounds) {
      List<ReviewResponse> rounds = priorRounds == null ? List.of() : priorRounds;
      return new PreviousRound(
          effectivePreviousFindings(rounds),
          sharedAcrossRounds(rounds),
          effectivePreviousRoundIndex(rounds));
    }

    /** {@code findings} alone, as the newest round's, with the names shared among them. */
    static PreviousRound of(List<ReviewResponse.Finding> findings) {
      return new PreviousRound(
          findings, findings == null ? Set.of() : sharedPostedLocators(findings), 0);
    }

    /**
     * The comments that may clear {@code finding}, one of this round's: those written since that
     * copy appeared on the pull request, or none when a directive may not name it.
     */
    List<GitHubCommentClient.IssueComment> clearing(
        ReviewResponse.Finding finding, ConversationComments conversation) {
      return conversationMayName(finding, sharedNames)
          ? conversation.since(position, finding).after()
          : List.of();
    }
  }

  /**
   * Whether {@code namingText} names the finding by both its whole locator and its own content —
   * the two-part naming both conversation directives require.
   */
  private static boolean namesFinding(String namingText, Locator locator, String anchor) {
    return printedForms(anchor)
        .anyMatch(form -> namesLocator(namingText, locator, form) && namingText.contains(form));
  }

  private static boolean namesPathAndLine(String namingText, Locator locator, String anchor) {
    return printedForms(anchor).anyMatch(form -> namesLocator(namingText, locator, form));
  }

  /**
   * The anchor as written, and as the summary's raw markdown carries it ({@link
   * MarkdownSafe#inline}): a comment built by copying the source, as an agent reading the comment
   * through the API does, holds the escaped form (#1463).
   */
  private static Stream<String> printedForms(String anchor) {
    return Stream.of(anchor, MarkdownSafe.inline(anchor)).distinct();
  }

  /**
   * Whether {@code body} names {@code path:line} as a whole locator. A bare {@code contains} would
   * let a comment about {@code src/A.java:10} clear the distinct finding at {@code src/A.java:1},
   * whose locator is a prefix of it — an over-clear, and the direction that must never happen — so
   * a match the following character continues is skipped and the scan continues.
   *
   * <p>Rejecting only a following <em>digit</em> was too narrow: it left every other continuation
   * of the line-number token reading as a whole match. {@code src/A.java:10-12} (a maintainer
   * naming a range) and {@code src/A.java:10x} both cleared the finding at line 10, and a locator
   * whose printed form the summary never emits is not a naming this hatch may act on. The summary
   * prints {@code path:line} followed by a space, a backtick or an em dash, and the documented
   * directive form ({@code @thrillhousebot resolved path/to/File.java:42 — <title>}) is spelled the
   * same way, so no legitimate naming ends in one of these characters — under-clearing here only
   * leaves the finding held for one more round, which is the safe direction.
   *
   * <p>One spaced-range reading is overruled: the documented {@code path:line — <title>} form with
   * a title that opens with a digit ({@code src/A.java:1 — 2 call sites of this SQL injection}) is
   * spelled exactly like a spaced range, and it is the very form the summary prints (#653). Only
   * the clearing path can tell the two apart, because only it holds the finding: when the em dash
   * the summary prints is followed by this finding's full {@code anchor}, the comment is the
   * printed row itself — a range's end line is a number, not the finding's title — so the match
   * counts ({@link #separatorLeadsOwnContent}).
   */
  private static boolean namesLocator(String body, Locator named, String anchor) {
    return named.forms().anyMatch(locator -> findsForm(body, locator, anchor));
  }

  /** {@link #namesLocator} for one of a {@link Locator}'s forms, which is all it is handed. */
  private static boolean findsForm(String body, String locator, String anchor) {
    for (var at = body.indexOf(locator); at >= 0; at = body.indexOf(locator, at + 1)) {
      var after = at + locator.length();
      if (after >= body.length()) {
        return true;
      }
      if (!continuesLocator(body, after)
          && (!startsSpacedRange(body, after) || separatorLeadsOwnContent(body, after, anchor))) {
        return true;
      }
    }
    return false;
  }

  /** The separator the summary prints between a finding's locator and its title: the em dash. */
  private static final char PRINTED_SEPARATOR = '—';

  /**
   * Whether the text after a locator reads as the summary's own printed row: the em dash separator
   * followed by this finding's full content anchor, exactly as printed. Only {@link
   * #PRINTED_SEPARATOR} qualifies — a spaced hyphen or en dash is how a range is typed, and a range
   * whose end line happens to equal the title's leading digits ({@code :1 - 2 call sites …} for a
   * finding titled {@code 2 call sites …}) must stay a range; the summary never prints those
   * separators, so refusing them costs no printed-form naming. {@code ..} is git range syntax and
   * never the printed separator either, so a dotted range stays a range whatever follows it.
   *
   * <p>Only called on a spaced-range reading, which puts a separator character past the spacing —
   * {@code skipSpacing} is deterministic, so {@code at} lands on it and never past the end.
   */
  private static boolean separatorLeadsOwnContent(String body, int after, String anchor) {
    var at = skipSpacing(body, after);
    if (body.charAt(at) != PRINTED_SEPARATOR) {
      return false;
    }
    at = skipSpacing(body, at + 1);
    return body.startsWith(anchor, at);
  }

  /**
   * A line range whose separator is not adjacent to the line number: {@code :1 - 3}, {@code :1 –
   * 3}, {@code :1..3}. {@link #continuesLocator} catches only the adjacent spellings, and a range
   * is written both ways about equally often.
   *
   * <p>The trailing digit is what tells a range apart from the documented {@code path:line —
   * <title>} separator, which is spelled identically up to that point, so it is required rather
   * than optional: {@code :1 — SQL injection} still clears the finding. A title that opens with a
   * digit ({@code :1 — 2 call sites}) therefore reads as a range here; the clearing path recovers
   * that case by matching the text after the separator against the finding's own title ({@link
   * #separatorLeadsOwnContent}), and where no finding set is available the rejection stays — an
   * under-clear holds the finding one more round, whereas an over-clear drops it silently.
   *
   * <p>Written as a scan rather than a pattern so the separator test is literally {@link #isDash},
   * the one {@link #continuesLocator} applies to the adjacent spelling. An enumerated character
   * class drifts from the category test the moment either is edited, and the two guards disagreeing
   * about the same character means a dash rejected adjacent is accepted spaced — the over-clear
   * this exists to stop, arrived at through the fix for it.
   */
  private static boolean startsSpacedRange(String body, int after) {
    var at = skipSpacing(body, after);
    if (at < body.length() && isDash(body.charAt(at))) {
      at++;
    } else if (at + 1 < body.length() && body.charAt(at) == '.' && body.charAt(at + 1) == '.') {
      // The whole run, not two: 1...3 is git's own triple-dot range, and stopping at two would
      // leave the third dot where the end line is expected and read the range as a whole locator.
      while (at < body.length() && body.charAt(at) == '.') {
        at++;
      }
    } else {
      return false;
    }
    at = skipSpacing(body, at);
    return at < body.length() && Character.isDigit(body.charAt(at));
  }

  /**
   * Index of the first character at or after {@code from} that is not range spacing.
   *
   * <p>Spacing is every horizontal space, not just the ASCII one: a no-break space or a narrow
   * no-break space reaches comment text through copy-paste and locale-aware autocorrect, and a
   * separator this does not step over stops reading as a range and clears a finding the comment
   * only named the start of. Line terminators are deliberately excluded even though {@link
   * Character#isWhitespace} counts them — a {@code - 3} on the next line is a markdown list item,
   * and reading it as a range would under-clear on ordinary prose rather than on a range.
   */
  private static int skipSpacing(String body, int from) {
    var at = from;
    var limit = Math.min(body.length(), from + MAX_RANGE_SPACING);
    while (at < limit) {
      var c = body.codePointAt(at);
      if (!isHorizontalSpace(c)) {
        break;
      }
      at += Character.charCount(c);
    }
    return at;
  }

  /**
   * Whether code point {@code c} spaces text apart on one line. {@code isSpaceChar} misses only the
   * tab.
   *
   * <p>Format characters ({@code Cf}) count as spacing here, the same category {@link
   * #continuesLocator} counts as a continuation: an invisible character inside a range's spacing
   * ({@code :1 -<U+200B>3}) otherwise fails the trailing-digit test, the range stops being
   * recognized, and {@code :1} reads as a whole locator — the over-clear direction. Stepping over
   * it keeps the range reading, which at worst under-clears.
   */
  private static boolean isHorizontalSpace(int c) {
    return Character.isSpaceChar(c) || c == '\t' || Character.getType(c) == Character.FORMAT;
  }

  /**
   * Whether {@code c} extends the locator's line-number token rather than ending it: any letter or
   * digit, the {@code _} an identifier continues with, or any dash a line range continues with.
   *
   * <p>Every dash counts, not just the ASCII hyphen: smart-punctuation autocorrect rewrites a typed
   * {@code 1-3} to an en dash, and a range copied out of prose can carry an em dash or a minus
   * sign. Missing one of those clears a finding the comment only named the start of, which is the
   * over-clear direction this guard exists to stop; treating a dash that turns out not to be a
   * range as a continuation only under-clears, and the maintainer can say so again.
   *
   * <p>Format characters ({@code Cf}: a zero-width space or joiner, a soft hyphen, a BOM) count as
   * continuations too. They are neither letters nor dashes nor {@code Zs} space, so without this a
   * U+200B between the line number and the range dash left {@code :1} reading as a whole locator,
   * over-clearing the finding at line 1 even though the comment names a range. A soft hyphen is
   * what some editors insert at a hyphenation point, and the zero-width characters arrive by
   * copy-paste from rendered pages; reading them as continuations errs safe — the locator stops
   * being whole and the finding is held.
   *
   * <p>Classified by code point, not UTF-16 char: a supplementary-plane {@code Cf} such as U+E0001
   * arrives as a surrogate pair, and {@code Character.getType(char)} on either half reports a
   * surrogate rather than {@code FORMAT}, which would let an astral format character end the token
   * and over-clear the same way.
   */
  private static boolean continuesLocator(String body, int at) {
    var c = body.codePointAt(at);
    return Character.isLetterOrDigit(c)
        || c == '_'
        || isDash(c)
        || Character.getType(c) == Character.FORMAT;
  }

  /**
   * Whether {@code c} is a dash a line range may be written with — the whole {@code Pd} category
   * plus the minus sign, which Unicode files under {@code Sm} but readers and autocorrect treat as
   * a hyphen.
   *
   * <p>The category test rather than an enumeration: {@code Pd} holds a fullwidth hyphen-minus and
   * a wave dash as well as the four dashes anyone lists from memory, and a range typed on a CJK
   * keyboard is not a rarer input than one carrying an en dash from smart punctuation. Both places
   * that ask this question call here, so neither can drift into accepting a dash the other rejects.
   */
  private static boolean isDash(int c) {
    return Character.getType(c) == Character.DASH_PUNCTUATION || c == '−';
  }

  /**
   * Whether a clear directive written as a reply on a finding's own review thread applies to that
   * thread's finding (#1066). The thread names the finding, so a bare {@code @thrillhousebot
   * resolved} closes it. A reply that names any {@code path:line} closes it only when one of them
   * is this finding's own locator, whole ({@link #namesWholeLocator}): a directive naming another
   * line of the same file, or another file, is about another finding, and the safe reading of it is
   * to close nothing here. {@link MaintainerReplyService} decides with this same rule when it
   * resolves the thread, and the review applies it to the status.
   *
   * @param path the file the thread's root comment is on
   * @param lines the lines the finding may be cited at (null entries are ignored)
   */
  static boolean threadDirectiveNamesItsFinding(
      String body, String path, Collection<Integer> lines) {
    var naming = namingText(body);
    if (!LOCATOR_SHAPE.matcher(naming).find()) {
      return true;
    }
    return path != null
        && lines.stream()
            .filter(Objects::nonNull)
            .anyMatch(line -> namesWholeLocator(naming, Locator.of(path, line)));
  }

  /**
   * Whether {@code naming} carries {@code locator} as a whole token: not continued after it (as
   * {@link #namesLocator} reads the end, with no spaced range) and not a longer path before it, so
   * {@code other/src/A.java:5} does not name {@code src/A.java:5}.
   */
  private static boolean namesWholeLocator(String naming, Locator named) {
    return named.forms().anyMatch(locator -> findsWholeForm(naming, locator));
  }

  /** {@link #namesWholeLocator} for one of a {@link Locator}'s forms, which is all it is handed. */
  private static boolean findsWholeForm(String naming, String locator) {
    for (var at = naming.indexOf(locator); at >= 0; at = naming.indexOf(locator, at + 1)) {
      var after = at + locator.length();
      var whole =
          (at == 0 || !isPathChar(naming.charAt(at - 1)))
              && (after >= naming.length()
                  || (!continuesLocator(naming, after) && !startsSpacedRange(naming, after)));
      if (whole) {
        return true;
      }
    }
    return false;
  }

  /** A character a repository path can hold, so one before a locator makes it a longer path. */
  private static boolean isPathChar(char c) {
    return Character.isLetterOrDigit(c) || c == '/' || c == '.' || c == '_' || c == '-';
  }

  /**
   * Note on a finding a maintainer closed with a clear directive written on its own review thread
   * (#1066). Distinct from {@link #conversationClearedNote}: the reply on the thread already
   * acknowledged the directive, so the thread gets no second reply when the review resolves it.
   */
  static String threadClearedNote(BotIdentity botIdentity) {
    return "Cleared by a maintainer's @"
        + botIdentity.primaryMention()
        + " resolved reply on its review thread.";
  }

  /**
   * Whether a maintainer cleared this finding with a clear directive replied on its own thread
   * (#1066): a non-bot reply from an author with confirmed write access that uses the directive
   * ({@link #isClearDirective}) on the thread located by the finding's marker and own key or
   * content ({@link #markerRootComment}), naming no other finding ({@link
   * #threadDirectiveNamesItsFinding}). A thread found by title alone is not enough: clearing is the
   * dangerous direction.
   */
  private static boolean clearedOnOwnThread(
      ReviewResponse.Finding finding,
      int findingId,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    var root = markerRootComment(finding, findingId, inlineComments, botIdentity);
    if (root == null) {
      return false;
    }
    var lines = ownThreadLines(finding, root, inlineComments);
    if (humanReplies(root, inlineComments, botIdentity, writers).stream()
        .noneMatch(
            body ->
                isClearDirective(body, botIdentity)
                    && threadDirectiveNamesItsFinding(body, finding.file(), lines))) {
      return false;
    }
    Log.infof(
        "Clearing previous finding '%s' (%s:%d) — a maintainer replied an @thrillhousebot"
            + " resolved directive on its review thread",
        LogSafe.oneLine(finding.title()), LogSafe.oneLine(finding.file()), finding.line());
    return true;
  }

  /**
   * The lines a directive on a bot thread may name for that thread's finding: the lines GitHub
   * shows the thread at now and when it was posted, and, on a thread posted on removed lines, the
   * finding's own head-side line its marker carries (#1360). {@link MaintainerReplyService} and
   * {@link #ownThreadLines} use the same set, so the reply and the review agree.
   */
  static List<Integer> threadLines(GitHubReviewClient.PullRequestComment root) {
    var lines = new ArrayList<Integer>();
    lines.add(root.line());
    lines.add(root.originalLine());
    SuggestionFormatter.parseMarkedLine(root.body()).ifPresent(lines::add);
    return lines;
  }

  /**
   * The lines a directive on the finding's own thread may name: its line, and, when the thread is
   * on removed lines (its marker carries the line), the lines GitHub shows it at too ({@link
   * #threadLines}). A thread on the new file keeps its finding's line only, as before.
   */
  private static List<Integer> ownThreadLines(
      ReviewResponse.Finding finding,
      long rootId,
      List<GitHubReviewClient.PullRequestComment> inlineComments) {
    for (var c : inlineComments) {
      if (c.id() == rootId && SuggestionFormatter.parseMarkedLine(c.body()).isPresent()) {
        var lines = threadLines(c);
        lines.add(finding.line());
        return lines;
      }
    }
    return List.of(finding.line());
  }

  /** A non-bot conversation comment with a body whose author holds confirmed write access. */
  private static boolean isMaintainerConversationComment(
      GitHubCommentClient.IssueComment comment, BotIdentity botIdentity, VerifiedWriters writers) {
    return comment != null
        && comment.body() != null
        && comment.user() != null
        && !botIdentity.matches(comment.user().login())
        && writers.isWriter(comment.user().login(), comment.authorAssociation());
  }

  /**
   * The text that identifies a finding in prose: its title, or its description when it has no
   * usable title (the same fallback {@link #bodyCarriesOwnContent} uses, for the same reason — the
   * bot renders a null title as the literal {@code "null"}, which names nothing). {@code null} when
   * the finding carries neither, so it can never be cleared by content it does not have.
   */
  private static String ownContentAnchor(ReviewResponse.Finding finding) {
    String title = finding.title();
    if (title != null && !title.isBlank()) {
      return title;
    }
    String description = finding.description();
    return description == null || description.isBlank() ? null : description;
  }

  /**
   * Rewrites a model-reported {@code unresolved} to {@code resolved} when a maintainer cleared that
   * finding from the PR conversation ({@link #clearedInConversation}). The model never sees the
   * conversation, so without this pass a finding the maintainer explicitly closed keeps being
   * reported unresolved and keeps holding APPROVE — the same dead end the backstop had (#548).
   *
   * <p>Only a finding reported {@code unresolved} is cleared: a {@code justified}/{@code
   * resolved}/{@code superseded} verdict is already an accounting, and an id outside the prior
   * round names no finding to check. A cleared finding is resolved once, however many times the
   * model reported it: its first {@code resolved} or {@code unresolved} entry becomes the clear's
   * {@code resolved}, and its later ones are dropped, so the round counts it as one resolved
   * finding, and, when it was cleared on the PR conversation, its thread still gets the reply that
   * records the clear.
   */
  List<ReviewResponse.PreviousFindingStatus> clearNamedInConversation(
      List<ReviewResponse.Finding> previous,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      ConversationComments conversation,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    return clearNamedInConversation(
        previous, statuses, conversation, List.of(), botIdentity, writers);
  }

  /**
   * Same as above, also applying a clear directive a maintainer replied on the finding's own review
   * thread ({@link #clearedOnOwnThread}, #1066). The model reads that reply as conversation and may
   * still answer {@code unresolved}; the directive is an instruction, so it is applied here the way
   * the conversation one is.
   */
  List<ReviewResponse.PreviousFindingStatus> clearNamedInConversation(
      List<ReviewResponse.Finding> previous,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      ConversationComments conversation,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    return clearNamedInConversation(
        PreviousRound.of(previous), statuses, conversation, inlineComments, botIdentity, writers);
  }

  /**
   * Same as above over {@code previous}, whose shared names ({@link PreviousRound#sharedNames})
   * cover every finding a directive is read against this round. A comment from before that round's
   * copy of a finding appeared on the pull request is about an earlier one, and does not clear it
   * (#1897).
   */
  List<ReviewResponse.PreviousFindingStatus> clearNamedInConversation(
      PreviousRound previous,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      ConversationComments conversation,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    if (statuses == null || statuses.isEmpty()) {
      return statuses == null ? List.of() : statuses;
    }
    var cleared =
        clearedNotes(previous, statuses, conversation, inlineComments, botIdentity, writers);
    if (cleared.isEmpty()) {
      return statuses;
    }
    var rewritten = new ArrayList<ReviewResponse.PreviousFindingStatus>(statuses.size());
    var counted = new HashSet<Integer>();
    for (var status : statuses) {
      var id = status.id();
      var note = cleared.get(id);
      if (note == null
          || !(STATUS_UNRESOLVED.equalsIgnoreCase(status.status())
              || STATUS_RESOLVED.equalsIgnoreCase(status.status()))) {
        rewritten.add(status);
      } else if (counted.add(id)) {
        rewritten.add(new ReviewResponse.PreviousFindingStatus(id, STATUS_RESOLVED, note));
      }
    }
    return rewritten;
  }

  /**
   * The note each finding a maintainer cleared is resolved under ({@link #clearedNote}), by its id,
   * for every finding {@code statuses} reports {@code unresolved} under an id in {@code previous}.
   */
  private static Map<Integer, String> clearedNotes(
      PreviousRound previous,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      ConversationComments conversation,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    var findings = previous.findings();
    var cleared = new HashMap<Integer, String>();
    for (var status : statuses) {
      var id = status.id();
      if (STATUS_UNRESOLVED.equalsIgnoreCase(status.status())
          && id >= 1
          && id <= findings.size()
          && !cleared.containsKey(id)) {
        var finding = findings.get(id - 1);
        var note =
            clearedNote(
                finding,
                id,
                previous.clearing(finding, conversation),
                inlineComments,
                botIdentity,
                writers);
        if (note != null) {
          cleared.put(id, note);
        }
      }
    }
    return cleared;
  }

  /**
   * The note a cleared finding is resolved under, or {@code null} when no maintainer cleared it: a
   * directive on the PR conversation ({@link #clearedInConversation}) first, since its thread still
   * needs the reply that records the close, then one replied on its own thread ({@link
   * #clearedOnOwnThread}).
   */
  private static String clearedNote(
      ReviewResponse.Finding finding,
      int findingId,
      List<GitHubCommentClient.IssueComment> conversationComments,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    if (clearedInConversation(finding, conversationComments, botIdentity, writers)) {
      return conversationClearedNote(botIdentity);
    }
    return clearedOnOwnThread(finding, findingId, inlineComments, botIdentity, writers)
        ? threadClearedNote(botIdentity)
        : null;
  }

  /**
   * {@code statuses}, the effective previous round's, with each of its findings the stand-in rule
   * closes recorded {@code resolved} under {@link SecurityScan#STAND_IN_NOTE} (#1631): one {@code
   * standIns} closes at that round, that no newer round settled ({@link #settledPreviousIds}), that
   * this round reports {@code unresolved} or not at all, and that no one who may be a maintainer
   * answered ({@link #answeredByAMaintainer}). Its {@code unresolved} is rewritten in place; a
   * finding the round reported nothing on gets the status after the others, in id order. Recorded
   * by its id, the close is what a later round replays and settles, so the finding is neither
   * closed, counted nor superseded again (#470), and the backstop, which drops every finding a
   * status accounts for, does not hold it. A finding a maintainer answered keeps what the answer
   * gives it: the reply, clear or decline is weighed by the step that weighs it today, on this path
   * or the backstop's. Nothing is closed when the inline comments were not read in full ({@link
   * InlineComments#complete}): a reply the read missed would be taken for none.
   *
   * <p>An older round's finding is closed by the backstop ({@link #backstopEntry}).
   */
  static List<ReviewResponse.PreviousFindingStatus> closeStandInSecrets(
      ReviewContextLoader.ReviewContext ctx,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      BotIdentity botIdentity,
      BiPredicate<ReviewResponse.Finding, Integer> standIns) {
    if (!ctx.inlineCommentsRead().complete()) {
      return statuses;
    }
    var rounds = ctx.priorAiResponses();
    var previous = effectivePreviousFindings(rounds);
    var accounted = new HashSet<>(settledPreviousIds(rounds));
    statuses.stream()
        .filter(status -> !STATUS_UNRESOLVED.equalsIgnoreCase(status.status()))
        .forEach(status -> accounted.add(status.id()));
    var round = effectivePreviousRoundIndex(rounds);
    var closing = new TreeSet<Integer>();
    for (var id = 1; id <= previous.size(); id++) {
      if (!accounted.contains(id) && standIns.test(previous.get(id - 1), round)) {
        closing.add(id);
      }
    }
    if (closing.isEmpty()) {
      return statuses;
    }
    var shared = sharedAcrossRounds(rounds);
    closing.removeIf(
        id -> {
          var finding = previous.get(id - 1);
          return answeredByAMaintainer(
              finding,
              id,
              ctx.inlineComments(),
              ConversationComments.of(ctx, botIdentity),
              botIdentity,
              conversationMayName(finding, shared));
        });
    var rewritten = new ArrayList<ReviewResponse.PreviousFindingStatus>(statuses.size());
    var reported = new HashSet<Integer>();
    for (var status : statuses) {
      reported.add(status.id());
      rewritten.add(closing.contains(status.id()) ? standInClose(status.id()) : status);
    }
    for (var id : closing) {
      logStandInClose(previous.get(id - 1));
      if (!reported.contains(id)) {
        rewritten.add(standInClose(id));
      }
    }
    return rewritten;
  }

  /**
   * Whether someone who may be a maintainer answered {@code finding}, at {@code id} in the round
   * that raised it, which keeps the stand-in rule from closing it (#1631): a reply on its own
   * thread ({@link #answeredRootComment(ReviewResponse.Finding, int, List, BotIdentity,
   * VerifiedWriters)}), which a clear replied there is too, or a clear or decline directive naming
   * it on the PR conversation, read only when a directive may name it ({@code
   * conversationMayName}). Any non-bot author whose association could hold write access counts
   * here, confirmed or not ({@link #possibleWriters}), and so does a clear whenever it was written,
   * though one from before this copy appeared does not clear it ({@link
   * ConversationComments#since}): a read or a lookup that failed must not let the rule close a
   * finding a maintainer answered. Holding is the safe direction.
   */
  private static boolean answeredByAMaintainer(
      ReviewResponse.Finding finding,
      int id,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      ConversationComments conversation,
      BotIdentity botIdentity,
      boolean conversationMayName) {
    var writers = possibleWriters(inlineComments, conversation.all());
    if (answeredRootComment(finding, id, inlineComments, botIdentity, writers) != null) {
      return true;
    }
    return conversationMayName
        && (namedByClearDirective(finding, conversation.all(), botIdentity, writers)
            || !namingDeclines(
                    finding, maintainerDeclines(conversation.all(), botIdentity, writers))
                .isEmpty());
  }

  /**
   * Every author of {@code inlineComments} and {@code conversationComments}, taken as confirmed, so
   * that their association alone decides whether they may hold write access ({@link
   * VerifiedWriters#isWriter}). Read only to hold the stand-in rule's close, never to close.
   */
  private static VerifiedWriters possibleWriters(
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      List<GitHubCommentClient.IssueComment> conversationComments) {
    return VerifiedWriters.of(
        Stream.concat(
                inlineComments.stream().map(GitHubReviewClient.PullRequestComment::user),
                conversationComments.stream().map(GitHubCommentClient.IssueComment::user))
            .filter(Objects::nonNull)
            .map(GitHubReviewClient.ReviewResponse.User::login)
            .toList());
  }

  /** The effective round's status {@code id} closed by the stand-in rule (#1631). */
  private static ReviewResponse.PreviousFindingStatus standInClose(int id) {
    return new ReviewResponse.PreviousFindingStatus(
        id, STATUS_RESOLVED, SecurityScan.STAND_IN_NOTE);
  }

  /** Maps each previous finding's prompt id to its bot root comment, for thread resolution. */
  public Map<Integer, Long> matchFindingThreads(
      String previousAiResponseJson,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity) {
    return matchFindingThreads(
        parsePreviousFindings(previousAiResponseJson), inlineComments, botIdentity);
  }

  /** Same as the JSON overload, using findings already deserialized for this review. */
  public Map<Integer, Long> matchFindingThreads(
      List<ReviewResponse.Finding> previous,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity) {
    var threads = new HashMap<Integer, Long>();
    if (previous == null || previous.isEmpty()) {
      return threads;
    }
    for (var i = 0; i < previous.size(); i++) {
      Long rootId = rootCommentId(previous.get(i), i + 1, inlineComments, botIdentity);
      if (rootId != null) {
        threads.put(i + 1, rootId);
      }
    }
    return threads;
  }

  /**
   * Previous findings the model marked unresolved, as {@link Finding}s so they keep their original
   * risk and confidence when deciding whether the review may approve.
   */
  public List<Finding> unresolvedFindings(
      String previousAiResponseJson, List<ReviewResponse.PreviousFindingStatus> statuses) {
    return unresolvedFindings(parsePreviousFindings(previousAiResponseJson), statuses);
  }

  /** Same as the JSON overload, using findings already deserialized for this review. */
  public List<Finding> unresolvedFindings(
      List<ReviewResponse.Finding> previous, List<ReviewResponse.PreviousFindingStatus> statuses) {
    if (statuses == null || statuses.isEmpty()) {
      return List.of();
    }
    if (previous == null || previous.isEmpty()) {
      return List.of();
    }
    var unresolvedIds =
        statuses.stream()
            .filter(status -> STATUS_UNRESOLVED.equalsIgnoreCase(status.status()))
            .map(ReviewResponse.PreviousFindingStatus::id)
            .collect(Collectors.toCollection(HashSet::new));
    return unresolvedIds.stream()
        .mapToInt(Integer::intValue)
        .filter(id -> id >= 1 && id <= previous.size())
        .mapToObj(id -> Finding.fromAiResponse(previous.get(id - 1)))
        .toList();
  }

  /**
   * Rewrites a model-reported {@code unresolved} status to {@link #STATUS_SUPERSEDED} when the
   * prior finding's flagged code is no longer in the current diff (its file left the diff or the
   * anchored hunk vanished, typically after a force-push). The model reports on the <em>prior</em>
   * round's findings and can hold one open even though the code it targeted no longer exists;
   * presence is judged deterministically via {@link DiffLineResolver#isFindingPresent} on the
   * finding's persisted {@code suggestion_old} anchor — the same predicate the approve backstop
   * uses — so a vanished finding no longer blocks APPROVE.
   *
   * <p>A finding without a file cannot be placed in the diff at all, so its status is left
   * untouched — clearing is the dangerous direction, and "cannot verify" must not read as "gone".
   * Statuses other than {@code unresolved}, or with an id outside the prior round, also pass
   * through unchanged.
   */
  public List<ReviewResponse.PreviousFindingStatus> supersedeVanished(
      String previousAiResponseJson,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      DiffLineResolver lineResolver) {
    return supersedeVanished(previousAiResponseJson, statuses, lineResolver, Map.of());
  }

  /** Rename-aware variant used by the review verdict path. */
  public List<ReviewResponse.PreviousFindingStatus> supersedeVanished(
      String previousAiResponseJson,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets) {
    return supersedeVanished(
        previousAiResponseJson, statuses, lineResolver, renameTargets, Set.of());
  }

  /**
   * Rename- and settle-aware variant: a finding a newer round already closed ({@code settledIds},
   * {@link #settledPreviousIds}) is left untouched rather than rewritten to {@code superseded} when
   * its code later leaves the diff — the close already accounted for it, and a phantom supersede
   * would pin {@code hasSupersededPrevious} on and re-post the summary every push (#470).
   */
  public List<ReviewResponse.PreviousFindingStatus> supersedeVanished(
      String previousAiResponseJson,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets,
      Set<Integer> settledIds) {
    return supersedeVanished(
        previousAiResponseJson, statuses, lineResolver, renameTargets, settledIds, -1);
  }

  /**
   * Variant that knows the position among the prior rounds (newest first) of the round the statuses
   * report on, {@code previousRound}, so a finding whose file is unchanged since that round is
   * never superseded, whatever its anchor reads (#1318, #1319), and a finding whose flagged code
   * left the diff while the replacement it suggested landed is {@code resolved} rather than
   * superseded ({@link #replacementLanded}). {@code -1} when the round is not known.
   */
  public List<ReviewResponse.PreviousFindingStatus> supersedeVanished(
      String previousAiResponseJson,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets,
      Set<Integer> settledIds,
      int previousRound) {
    if (statuses == null || statuses.isEmpty() || lineResolver == null) {
      return statuses == null ? List.of() : statuses;
    }
    var previous = parsePreviousFindings(previousAiResponseJson);
    if (previous.isEmpty()) {
      return statuses;
    }
    var rewritten = new ArrayList<ReviewResponse.PreviousFindingStatus>(statuses.size());
    for (var status : statuses) {
      if (!settledIds.contains(status.id())
          && hasVanished(status, previous, lineResolver, renameTargets, previousRound)) {
        rewritten.add(
            vanishedStatus(
                status.id(), previous.get(status.id() - 1), lineResolver, renameTargets));
      } else {
        rewritten.add(status);
      }
    }
    return rewritten;
  }

  /**
   * The status of a finding of the effective previous round whose flagged code left the diff:
   * {@code resolved} when the replacement it suggested is in its file ({@link #replacementLanded}),
   * else {@code superseded}.
   */
  private static ReviewResponse.PreviousFindingStatus vanishedStatus(
      int id,
      ReviewResponse.Finding finding,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets) {
    if (replacementLanded(finding, lineResolver, renameTargets)) {
      Log.infof(
          "Resolving previous finding #%d — its targeted code left the diff and its suggested"
              + " replacement is in the file",
          id);
      return new ReviewResponse.PreviousFindingStatus(id, STATUS_RESOLVED, REPLACEMENT_LANDED_NOTE);
    }
    Log.infof(
        "Superseding previous finding #%d — its targeted code is no longer in the current diff",
        id);
    return new ReviewResponse.PreviousFindingStatus(id, STATUS_SUPERSEDED, SUPERSEDED_NOTE);
  }

  /**
   * Adds deterministic statuses when the model omits a prior finding entirely. Vanished findings
   * become superseded; findings moved by a content-identical pure rename remain unresolved because
   * their flagged code is unchanged. This keeps the regenerated summary and approval gate in sync
   * even when {@code previous_findings_status} is empty.
   */
  public List<ReviewResponse.PreviousFindingStatus> addUnreportedVanished(
      List<ReviewResponse.Finding> previous,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets) {
    return addUnreportedVanished(previous, statuses, lineResolver, renameTargets, Set.of());
  }

  /**
   * Settle-aware variant: a prior finding a newer round already closed ({@code settledIds}, {@link
   * #settledPreviousIds}) is not re-emitted here — neither superseded when its code left the diff
   * nor held as unresolved — because the close already accounted for it. Re-superseding it pins
   * {@code hasSupersededPrevious} on and re-posts the summary every push while suppressing the
   * follow-up delta (#470). Its id slot is still skipped by position, so no id shifts.
   */
  public List<ReviewResponse.PreviousFindingStatus> addUnreportedVanished(
      List<ReviewResponse.Finding> previous,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets,
      Set<Integer> settledIds) {
    return addUnreportedVanished(previous, statuses, lineResolver, renameTargets, settledIds, -1);
  }

  /**
   * Variant that knows the position among the prior rounds (newest first) of the round {@code
   * previous} came from, {@code previousRound}: an unreported finding whose file is unchanged since
   * then gets no status here, so the backstop holds it (#1318, #1319), and one whose suggested
   * replacement landed is {@code resolved} ({@link #replacementLanded}).
   */
  public List<ReviewResponse.PreviousFindingStatus> addUnreportedVanished(
      List<ReviewResponse.Finding> previous,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets,
      Set<Integer> settledIds,
      int previousRound) {
    if (previous == null || previous.isEmpty() || lineResolver == null) {
      return statuses == null ? List.of() : statuses;
    }
    var result = new ArrayList<>(statuses == null ? List.of() : statuses);
    var reportedIds =
        result.stream()
            .map(ReviewResponse.PreviousFindingStatus::id)
            .collect(Collectors.toCollection(HashSet::new));
    for (int index = 0; index < previous.size(); index++) {
      var id = index + 1;
      var finding = previous.get(index);
      if (reportedIds.contains(id) || settledIds.contains(id) || finding.file() == null) {
        continue;
      }
      var currentPath = renameTargets.getOrDefault(finding.file(), finding.file());
      if (currentPath.isBlank()) {
        // A content-identical rename is deliberately absent from the reviewable diff. The anchor
        // therefore cannot be resolved at either path, but the unchanged finding must keep holding
        // approval when the model silently omits it.
        result.add(
            new ReviewResponse.PreviousFindingStatus(
                id, STATUS_UNRESOLVED, PURE_RENAME_UNRESOLVED_NOTE));
      } else if (!unchangedSince(previousRound, finding, lineResolver)
          && !lineResolver.isFindingStillPresent(finding, currentPath)) {
        result.add(vanishedStatus(id, finding, lineResolver, renameTargets));
      }
    }
    return result;
  }

  /**
   * The guard that makes "superseded" impossible on an unchanged head (#932): when this round
   * reviews the very commit the round that raised the findings reviewed, the code those findings
   * target cannot have left the diff, so every {@code superseded} status — rewritten in by {@link
   * #supersedeVanished} or {@link #addUnreportedVanished} because an anchor could not be located,
   * or reported by the model itself — is held {@code unresolved} instead. An anchor that fails to
   * match on an unchanged head is a location problem (a redacted quote, a drifted or invented one),
   * never evidence of a fix, and reading it as "left the diff" dropped a still-open finding out of
   * the counts, Key Findings and the approval gate.
   *
   * <p>When the head moved, or whether it moved is unknown ({@code headUnchanged} false), the
   * statuses pass through untouched.
   */
  public static List<ReviewResponse.PreviousFindingStatus> holdSupersededOnUnchangedHead(
      List<ReviewResponse.PreviousFindingStatus> statuses, boolean headUnchanged) {
    if (!headUnchanged) {
      return statuses;
    }
    return statuses.stream()
        .map(
            status ->
                STATUS_SUPERSEDED.equalsIgnoreCase(status.status())
                    ? new ReviewResponse.PreviousFindingStatus(
                        status.id(), STATUS_UNRESOLVED, HEAD_UNCHANGED_NOTE)
                    : status)
        .toList();
  }

  private static boolean hasVanished(
      ReviewResponse.PreviousFindingStatus status,
      List<ReviewResponse.Finding> previous,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets,
      int previousRound) {
    if (!STATUS_UNRESOLVED.equalsIgnoreCase(status.status())) {
      return false;
    }
    var id = status.id();
    if (id < 1 || id > previous.size()) {
      return false;
    }
    var finding = previous.get(id - 1);
    if (finding.file() == null || unchangedSince(previousRound, finding, lineResolver)) {
      return false;
    }
    var currentPath = renameTargets.getOrDefault(finding.file(), finding.file());
    if (currentPath.isBlank()) {
      return false;
    }
    return !lineResolver.isFindingStillPresent(finding, currentPath);
  }

  /**
   * Re-checks a maintainer's decline against the code before it is recorded {@code justified}. The
   * model reports a decline as an outcome; this step treats it as a <em>claim</em>. When the code
   * the review actually saw plainly contradicts the rebuttal's premise ({@link
   * RebuttalContradiction}), the status is rewritten back to {@code unresolved} with a one-line
   * note quoting both the claim and the contradicting line — so a correct finding is not closed by
   * an incorrect rebuttal, and only declines that survive the re-check are safe to remember.
   *
   * <p>Trusting the maintainer stays the default; every leg below must hold before an override
   * fires, and any one of them missing leaves the {@code justified} status untouched:
   *
   * <ul>
   *   <li>the re-check is enabled ({@code thrillhousebot.review.decline-recheck-enabled});
   *   <li>the finding's own thread is identifiable and carries <em>exactly one</em> maintainer
   *       reply. One reply is the decline, and the re-check pushes back once; a second human reply
   *       is the maintainer answering that push-back, and it always wins — that is the guaranteed
   *       escape hatch, and it is why the override cannot recur round after round;
   *   <li>{@link RebuttalContradiction} finds a contradiction, which it only reports for a premise
   *       refutable from code text. A rebuttal about style, intent, accepted risk, or priority
   *       matches nothing and keeps the decline.
   * </ul>
   *
   * <p>Overridden findings re-enter the ordinary {@code unresolved} path — they hold APPROVE
   * exactly like a model-reported unresolved status and are never re-posted as new findings, so the
   * maintainer is not asked to answer the same comment twice.
   *
   * <p>A decline reaches this step by one of two surfaces. On a finding's review thread it is the
   * maintainer's reply, which the model reads and reports as {@code justified}; that is the path
   * above. A finding published with no thread — collapsed under "Things to double-check", or listed
   * as unanchored — has no such reply to give, and the model never sees the PR conversation, so a
   * decline written there as an {@code @thrillhousebot declined path:line — title} comment ({@link
   * #declineDirective}) arrives here as a model-reported {@code unresolved} and is applied by
   * {@link #declineNamedInConversation} after the thread pass: the finding is recorded {@code
   * justified}, unless the comment's reason fails the very same re-check, under the very same
   * one-push-back rule counted in directives instead of replies (#709). The passes are not
   * independent, and the order is the rule: the thread pass runs first and the conversation pass
   * reads its result. A finding declined on both surfaces can be rewritten twice in one round — a
   * thread decline the code contradicts is reopened, and a conversation decline naming the same
   * finding is then the maintainer's second answer, which records it justified unless its own
   * reason is contradicted too.
   *
   * <p>Before either pass, a {@code justified} must have a maintainer behind it ({@link
   * #withoutUnconfirmedDeclines}): the model reads every reply on a thread, and anyone who can
   * comment on the pull request can write one that reads like a decline. A {@code justified} on a
   * finding whose thread holds no reply from an author with confirmed write access ({@link
   * VerifiedWriters}) goes back to {@code unresolved}, and the conversation pass then records it
   * {@code justified} only when a maintainer's decline directive names it. This runs whether or not
   * the re-check is enabled and whether or not there is reviewed code: it asks who declined, not
   * whether the reason holds.
   *
   * @param conversationComments the PR conversation, read for decline directives naming findings
   *     the model still reports unresolved
   * @param writers the comment authors confirmed to hold write access to the repository
   * @param reviewedCode supplies the diff text the review call saw; resolved lazily because most
   *     rounds have no declined finding at all
   */
  public List<ReviewResponse.PreviousFindingStatus> recheckDeclines(
      List<ReviewResponse.Finding> previous,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      List<GitHubCommentClient.IssueComment> conversationComments,
      BotIdentity botIdentity,
      VerifiedWriters writers,
      Supplier<String> reviewedCode) {
    return recheckDeclines(
        PreviousRound.of(previous),
        statuses,
        inlineComments,
        conversationComments,
        botIdentity,
        writers,
        reviewedCode);
  }

  /**
   * Same as above over {@code round}, whose shared names ({@link PreviousRound#sharedNames}) cover
   * every finding a directive is read against this round.
   */
  public List<ReviewResponse.PreviousFindingStatus> recheckDeclines(
      PreviousRound round,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      List<GitHubCommentClient.IssueComment> conversationComments,
      BotIdentity botIdentity,
      VerifiedWriters writers,
      Supplier<String> reviewedCode) {
    if (statuses == null || statuses.isEmpty()) {
      return statuses == null ? List.of() : statuses;
    }
    var previous = round.findings();
    var explained =
        explainUnsettledReplies(previous, statuses, inlineComments, botIdentity, writers);
    var confirmed =
        withoutUnconfirmedDeclines(previous, explained, inlineComments, botIdentity, writers);
    var rechecked =
        recheckThreadDeclines(
            previous, confirmed, inlineComments, botIdentity, writers, reviewedCode);
    return declineNamedInConversation(
        round, rechecked, conversationComments, botIdentity, writers, reviewedCode);
  }

  /**
   * {@code statuses} with every {@code justified} that no maintainer stands behind put back to
   * {@code unresolved}. A decline is a maintainer's decision, so the model's reading of a thread is
   * accepted as one only when that thread carries a reply, with a body, from a non-bot author with
   * confirmed write access ({@link #humanReplies}). A reply from anyone else is context the model
   * may weigh and nothing more: it cannot close a finding, however the model read it.
   *
   * <p>Only a status naming a finding of the previous round is touched; an id outside it names
   * nothing and closes nothing. A model status never arrives here with one: {@link
   * ModelStatusScreen} drops a status that names no listed finding as soon as the review call
   * returns ({@code UnconfirmedDeclineAcrossRoundsTest}). A finding declined with a directive on
   * the PR conversation is restored by {@link #declineNamedInConversation}, which runs on this
   * pass's result.
   *
   * <p>The verdict path runs this first, before the supersede pass, so a finding put back to {@code
   * unresolved} whose code has left the diff is superseded like any other; {@link #recheckDeclines}
   * runs it again, which changes nothing the second time and keeps every caller of the re-check
   * under the rule.
   */
  public static List<ReviewResponse.PreviousFindingStatus> withoutUnconfirmedDeclines(
      List<ReviewResponse.Finding> previous,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    if (previous == null || !hasDecline(statuses)) {
      return statuses;
    }
    var comments =
        inlineComments == null ? List.<GitHubReviewClient.PullRequestComment>of() : inlineComments;
    var rewritten = new ArrayList<ReviewResponse.PreviousFindingStatus>(statuses.size());
    for (var status : statuses) {
      var id = status.id();
      if (!STATUS_JUSTIFIED.equalsIgnoreCase(status.status())
          || id < 1
          || id > previous.size()
          || declinedByMaintainerOnThread(
              previous.get(id - 1), id, comments, botIdentity, writers)) {
        rewritten.add(status);
        continue;
      }
      var finding = previous.get(id - 1);
      Log.infof(
          "Keeping previous finding #%d '%s' (%s) open: it was reported justified, but no reply on"
              + " its thread comes from an author with confirmed write access",
          id,
          LogSafe.oneLine(finding.title()),
          LogSafe.oneLine(finding.file() + ":" + finding.line()));
      rewritten.add(
          new ReviewResponse.PreviousFindingStatus(
              id,
              STATUS_UNRESOLVED,
              RebuttalContradiction.unconfirmedDeclineNote(finding, botIdentity)));
    }
    return rewritten;
  }

  private static boolean declinedByMaintainerOnThread(
      ReviewResponse.Finding finding,
      int id,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    Long rootId = rootCommentId(finding, id, inlineComments, botIdentity);
    return rootId != null && !humanReplies(rootId, inlineComments, botIdentity, writers).isEmpty();
  }

  /**
   * The model's {@code unresolved} statuses on findings a maintainer answered on their own thread,
   * with the model's reason put under {@link RebuttalContradiction#REPLY_LEAD_IN} (#963). The model
   * weighs the reply against the finding on this path and gives its reason in the status note, but
   * the review body showed only the deterministic re-checks' notes: a maintainer who declined got
   * no answer on why the finding still blocks. Now the body carries the model's reason too ({@link
   * RebuttalContradiction#unsettledReplyNote}). The reply may decline or acknowledge the finding,
   * and nothing here reads which, so the note does not call it a decline. A {@code resolved} the
   * content check held ({@link ModelStatusScreen}) arrives here as an {@code unresolved} under the
   * check's note, which is put under the lead-in the same way. However many replies the thread
   * carries, the note names what settles the finding and asks for no further reply, which would be
   * weighed like the first (#1701).
   *
   * <p>Only while the re-check is enabled, as every decline note is, and only for a status with a
   * reason to show that does not already carry either lead-in.
   */
  private List<ReviewResponse.PreviousFindingStatus> explainUnsettledReplies(
      List<ReviewResponse.Finding> previous,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    if (!declineRecheckEnabled || previous == null || inlineComments == null) {
      return statuses;
    }
    return statuses.stream()
        .map(status -> explainedStatus(status, previous, inlineComments, botIdentity, writers))
        .toList();
  }

  private static ReviewResponse.PreviousFindingStatus explainedStatus(
      ReviewResponse.PreviousFindingStatus status,
      List<ReviewResponse.Finding> previous,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    var id = status.id();
    var note = status.note();
    if (!STATUS_UNRESOLVED.equalsIgnoreCase(status.status())
        || id < 1
        || id > previous.size()
        || note == null
        || note.isBlank()
        || RebuttalContradiction.explainsKeptFinding(note)) {
      return status;
    }
    Long rootId = rootCommentId(previous.get(id - 1), id, inlineComments, botIdentity);
    if (rootId == null || humanReplies(rootId, inlineComments, botIdentity, writers).isEmpty()) {
      return status;
    }
    return new ReviewResponse.PreviousFindingStatus(
        id, status.status(), RebuttalContradiction.unsettledReplyNote(note, botIdentity));
  }

  /**
   * A maintainer decline that may become a durable learning (#38): the finding it declined, the
   * maintainer's reason, and the comment that gave it.
   *
   * @param sourceCommentId the thread reply, or the PR-conversation comment, that declined it
   * @param onThread whether {@code sourceCommentId} is a review-thread reply (else a conversation
   *     comment), which decides the link a learning cites
   * @param author the GitHub login of the maintainer who declined first, recorded as the teacher
   * @param contributors every login whose words are in {@code reason}, {@code author} first; each
   *     must hold write access before the reason is stored
   */
  public record SurvivingDecline(
      ReviewResponse.Finding finding,
      String reason,
      long sourceCommentId,
      boolean onThread,
      String author,
      List<String> contributors) {

    public SurvivingDecline {
      contributors = List.copyOf(contributors);
    }
  }

  /** One maintainer comment that declined a finding, and the reason it gave. */
  private record DeclineSource(long commentId, boolean onThread, String author, String reason) {}

  /**
   * The declines of this round that are safe to remember across pull requests (#38) — the safeguard
   * #169 exists to provide. A decline recorded {@code justified} only means it stood this round; a
   * learning outlives the round, the pull request and the code it was argued against, so the bar
   * here is higher than the re-check's:
   *
   * <ul>
   *   <li>the decline re-check is enabled and had reviewed code to check against this round, so the
   *       {@code justified} it left standing was actually re-checked;
   *   <li>the finding is still {@code justified} after the re-check ({@code justifiedIds} is read
   *       off the round's final statuses, so a decline the code contradicted — PR #160's — is
   *       already {@code unresolved} and never arrives here);
   *   <li>every maintainer reply that declined it rests on a premise the code could not contradict
   *       ({@link RebuttalContradiction#assertsRefutablePremise}). That excludes a decline which
   *       stood only because the maintainer answered the re-check's push-back a second time, and a
   *       "this cannot run concurrently" decline whose refuting dispatch sat outside the diff — PR
   *       #160's exact shape — since the store would otherwise suppress a valid finding on every
   *       later pull request;
   *   <li>there is a non-blank reason to remember. A bare decline, like a bare 👎, says the finding
   *       was unwelcome but not why, and a learning without a why cannot be applied to new code.
   * </ul>
   *
   * <p>The reason is read where the re-check reads it: the finding's own thread first (every
   * write-capable human reply), else the {@code @thrillhousebot declined} directives naming it on
   * the PR conversation.
   *
   * @param justifiedIds ids (1-based, over {@code previous}) the round finally recorded justified
   */
  public List<SurvivingDecline> survivingDeclines(
      List<ReviewResponse.Finding> previous,
      Collection<Integer> justifiedIds,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      List<GitHubCommentClient.IssueComment> conversationComments,
      BotIdentity botIdentity,
      VerifiedWriters writers,
      Supplier<String> reviewedCode) {
    if (!declineRecheckEnabled
        || previous == null
        || justifiedIds == null
        || justifiedIds.isEmpty()
        || reviewedCode == null) {
      return List.of();
    }
    var code = reviewedCode.get();
    if (code == null || code.isBlank()) {
      return List.of();
    }
    var comments =
        inlineComments == null ? List.<GitHubReviewClient.PullRequestComment>of() : inlineComments;
    // Review threads are flat — every reply carries its root's id — so one pass groups them all.
    var repliesByRoot =
        comments.stream()
            .filter(c -> c.inReplyToId() != null)
            .collect(Collectors.groupingBy(GitHubReviewClient.PullRequestComment::inReplyToId));
    var surviving = new ArrayList<SurvivingDecline>();
    for (int id : new TreeSet<>(justifiedIds)) {
      if (id >= 1 && id <= previous.size()) {
        var finding = previous.get(id - 1);
        var sources =
            declineSources(
                finding, id, comments, repliesByRoot, conversationComments, botIdentity, writers);
        if (!sources.isEmpty()
            && sources.stream().allMatch(source -> isRememberable(source.reason()))) {
          surviving.add(survivingDecline(finding, sources));
        }
      }
    }
    return surviving;
  }

  /**
   * The standing declines on earlier rounds' threads that are safe to remember (#958), under every
   * rule {@link #survivingDeclines} applies to the effective previous round's: the re-check is
   * enabled and had reviewed code, the backstop recorded the decline {@code justified} after
   * re-checking it ({@link #heldPreviousFindings(List, List, ReplyThreads, List, DiffLineResolver,
   * Map, Supplier)}), and every write-capable reply on the thread is a non-blank reason resting on
   * no premise the code could contradict.
   *
   * <p>Such a status names no finding by id ({@link #EARLIER_ROUND_ID}), so the decline is read off
   * the thread the backstop located by the finding's marker and own content ({@link
   * ReviewResult.EarlierRound#threadRootId}). A status without that thread names nothing to learn
   * from and is skipped.
   *
   * @param statuses the round's final statuses
   */
  public List<SurvivingDecline> survivingEarlierRoundDeclines(
      List<ReviewResult.PreviousFindingStatus> statuses,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers,
      Supplier<String> reviewedCode) {
    var declined =
        statuses.stream()
            .filter(s -> STATUS_JUSTIFIED.equalsIgnoreCase(s.status()))
            .filter(s -> s.fromEarlierRound() && s.earlierRound().threadRootId() != null)
            .toList();
    if (!declineRecheckEnabled || declined.isEmpty() || reviewedCode == null) {
      return List.of();
    }
    var code = reviewedCode.get();
    if (code == null || code.isBlank()) {
      return List.of();
    }
    var repliesByRoot =
        inlineComments.stream()
            .filter(c -> c.inReplyToId() != null)
            .collect(Collectors.groupingBy(GitHubReviewClient.PullRequestComment::inReplyToId));
    var surviving = new ArrayList<SurvivingDecline>();
    for (var status : declined) {
      var sources =
          threadDeclineSources(
              status.earlierRound().threadRootId(), repliesByRoot, botIdentity, writers);
      if (!sources.isEmpty()
          && sources.stream().allMatch(source -> isRememberable(source.reason()))) {
        surviving.add(survivingDecline(status.earlierRound().finding(), sources));
      }
    }
    return surviving;
  }

  private static SurvivingDecline survivingDecline(
      ReviewResponse.Finding finding, List<DeclineSource> sources) {
    var first = sources.get(0);
    return new SurvivingDecline(
        finding,
        sources.stream().map(DeclineSource::reason).collect(Collectors.joining("\n\n")),
        first.commentId(),
        first.onThread(),
        first.author(),
        sources.stream().map(DeclineSource::author).distinct().toList());
  }

  private static boolean isRememberable(String reason) {
    // Never null: a thread reply is kept only with a body, and a directive's reason is joined text.
    return !reason.isBlank() && !RebuttalContradiction.assertsRefutablePremise(reason);
  }

  /**
   * The maintainer comments that declined {@code finding}: its thread's confirmed-writer human
   * replies when it has any, else the conversation directives naming it. Empty when neither surface
   * holds a decline — a {@code justified} the model reported with no maintainer text behind it.
   */
  private static List<DeclineSource> declineSources(
      ReviewResponse.Finding finding,
      int id,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      Map<Long, List<GitHubReviewClient.PullRequestComment>> repliesByRoot,
      List<GitHubCommentClient.IssueComment> conversationComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    Long rootId = rootCommentId(finding, id, inlineComments, botIdentity);
    if (rootId != null) {
      var replies = threadDeclineSources(rootId, repliesByRoot, botIdentity, writers);
      if (!replies.isEmpty()) {
        return replies;
      }
    }
    return conversationDeclineSources(finding, conversationComments, botIdentity, writers);
  }

  /** The confirmed writers' replies with a body on the thread rooted at {@code rootId}. */
  private static List<DeclineSource> threadDeclineSources(
      Long rootId,
      Map<Long, List<GitHubReviewClient.PullRequestComment>> repliesByRoot,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    return repliesByRoot.getOrDefault(rootId, List.of()).stream()
        .filter(c -> c.user() != null && !botIdentity.matches(c.user().login()))
        .filter(c -> writers.isWriter(c.user().login(), c.authorAssociation()))
        .filter(c -> c.body() != null && !c.body().isBlank())
        .map(c -> new DeclineSource(c.id(), true, c.user().login(), c.body()))
        .toList();
  }

  private static List<DeclineSource> conversationDeclineSources(
      ReviewResponse.Finding finding,
      List<GitHubCommentClient.IssueComment> conversationComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    String anchor = ownContentAnchor(finding);
    if (conversationComments == null || finding.file() == null || anchor == null) {
      return List.of();
    }
    var locator = Locator.of(finding.file(), finding.line());
    var sources = new ArrayList<DeclineSource>();
    for (var comment : conversationComments) {
      if (!isMaintainerConversationComment(comment, botIdentity, writers)) {
        continue;
      }
      for (var decline : conversationDeclines(comment.body(), botIdentity)) {
        if (namesFinding(decline.naming(), locator, anchor)) {
          sources.add(
              new DeclineSource(comment.id(), false, comment.user().login(), decline.reason()));
        }
      }
    }
    return sources;
  }

  /** The review-thread half of {@link #recheckDeclines}: the model's {@code justified} statuses. */
  private List<ReviewResponse.PreviousFindingStatus> recheckThreadDeclines(
      List<ReviewResponse.Finding> previous,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers,
      Supplier<String> reviewedCode) {
    if (!declineRecheckEnabled || !hasDecline(statuses)) {
      return statuses;
    }
    // An empty prior round and an empty comment list need no fast path of their own: the
    // id-range check and the thread lookup below already yield "no contradiction" for both.
    String code = reviewedCode == null ? null : reviewedCode.get();
    if (previous == null || inlineComments == null || code == null || code.isBlank()) {
      return statuses;
    }
    var rewritten = new ArrayList<ReviewResponse.PreviousFindingStatus>(statuses.size());
    for (var status : statuses) {
      var contradiction =
          declineContradiction(status, previous, inlineComments, botIdentity, writers, code);
      if (contradiction == null) {
        rewritten.add(status);
        continue;
      }
      Log.infof(
          "Re-opening previous finding #%d: the maintainer's decline claims '%s' but the reviewed"
              + " code shows '%s'",
          status.id(), contradiction.claim(), contradiction.evidence());
      rewritten.add(
          new ReviewResponse.PreviousFindingStatus(
              status.id(), STATUS_UNRESOLVED, contradiction.note()));
    }
    return rewritten;
  }

  /** Whether any status is a maintainer decline — the only kind this re-check looks at. */
  private static boolean hasDecline(List<ReviewResponse.PreviousFindingStatus> statuses) {
    return statuses.stream().anyMatch(s -> STATUS_JUSTIFIED.equalsIgnoreCase(s.status()));
  }

  /**
   * The conversation half of {@link #recheckDeclines}: rewrites a model-reported {@code unresolved}
   * whose finding a maintainer declined with the decline directive on the PR conversation ({@link
   * #conversationDeclineReasons}). Only {@code unresolved} entries with an id inside the prior
   * round are touched — a {@code resolved}, {@code justified} or {@code superseded} entry is
   * already settled, and an unplaceable id names nothing.
   *
   * <p>The code is resolved once, and only when at least one finding was declined this way: the
   * supplier concatenates every batch the review saw, and most rounds never need it.
   */
  private List<ReviewResponse.PreviousFindingStatus> declineNamedInConversation(
      PreviousRound round,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      List<GitHubCommentClient.IssueComment> conversationComments,
      BotIdentity botIdentity,
      VerifiedWriters writers,
      Supplier<String> reviewedCode) {
    var directives = maintainerDeclines(conversationComments, botIdentity, writers);
    var previous = round.findings();
    if (previous.isEmpty() || directives.isEmpty()) {
      return statuses;
    }
    var declines = new LinkedHashMap<Integer, List<String>>();
    var shared = round.sharedNames();
    for (var at = 0; at < statuses.size(); at++) {
      var status = statuses.get(at);
      var id = status.id();
      if (!STATUS_UNRESOLVED.equalsIgnoreCase(status.status())
          || id < 1
          || id > previous.size()
          || !conversationMayName(previous.get(id - 1), shared)) {
        continue;
      }
      var reasons = conversationDeclineReasons(previous.get(id - 1), directives);
      if (!reasons.isEmpty()) {
        declines.put(at, reasons);
      }
    }
    if (declines.isEmpty()) {
      return statuses;
    }
    String code = declineRecheckEnabled && reviewedCode != null ? reviewedCode.get() : null;
    var rewritten = new ArrayList<>(statuses);
    for (var entry : declines.entrySet()) {
      var id = statuses.get(entry.getKey()).id();
      rewritten.set(
          entry.getKey(),
          conversationDeclineStatus(id, previous.get(id - 1), entry.getValue(), code, botIdentity));
    }
    return rewritten;
  }

  /**
   * The status a conversation decline leaves on its finding. One push-back, then defer: a lone
   * directive's reason is re-checked against the code exactly as a lone thread reply is, and a
   * contradiction keeps the finding {@code unresolved} for one more round under the same note; a
   * second directive naming the finding is the maintainer answering that push-back and always wins,
   * as does a disabled re-check or a round with no reviewed code to check against. The reason is
   * handed to {@link RebuttalContradiction} raw, which strips quoted material itself; only the
   * clipped claim it returns is logged, and through {@link LogSafe} like every other maintainer- or
   * model-supplied value. The note quotes the claim and the contradicting code line, and the hint
   * after it is a code span, so the note is made ready for one ({@link
   * RebuttalContradiction#beforeACodeSpan}).
   */
  private static ReviewResponse.PreviousFindingStatus conversationDeclineStatus(
      int id,
      ReviewResponse.Finding finding,
      List<String> reasons,
      String reviewedCode,
      BotIdentity botIdentity) {
    var contradiction =
        reasons.size() == 1 && reviewedCode != null && !reviewedCode.isBlank()
            ? RebuttalContradiction.find(finding, reasons.get(0), reviewedCode).orElse(null)
            : null;
    if (contradiction == null) {
      Log.infof(
          "Recording previous finding #%d '%s' (%s) justified — a maintainer declined it in an"
              + " @thrillhousebot declined comment on the PR conversation",
          id,
          LogSafe.oneLine(finding.title()),
          LogSafe.oneLine(finding.file() + ":" + finding.line()));
      return new ReviewResponse.PreviousFindingStatus(
          id, STATUS_JUSTIFIED, conversationDeclinedNote(botIdentity));
    }
    Log.infof(
        "Re-opening previous finding #%d: the maintainer's conversation decline claims '%s' but the"
            + " reviewed code shows '%s'",
        id, LogSafe.oneLine(contradiction.claim()), LogSafe.oneLine(contradiction.evidence()));
    return new ReviewResponse.PreviousFindingStatus(
        id,
        STATUS_UNRESOLVED,
        RebuttalContradiction.beforeACodeSpan(contradiction.note())
            + conversationRecheckHint(botIdentity));
  }

  /**
   * The contradiction that disqualifies a {@code justified} status, or {@code null} when the
   * decline stands. Returning {@code null} is the conservative outcome and is what every unmatched,
   * absent, or ambiguous input produces.
   */
  private static RebuttalContradiction.Contradiction declineContradiction(
      ReviewResponse.PreviousFindingStatus status,
      List<ReviewResponse.Finding> previous,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers,
      String reviewedCode) {
    if (!STATUS_JUSTIFIED.equalsIgnoreCase(status.status())) {
      return null;
    }
    var id = status.id();
    if (id < 1 || id > previous.size()) {
      return null;
    }
    var finding = previous.get(id - 1);
    Long rootId = rootCommentId(finding, id, inlineComments, botIdentity);
    if (rootId == null) {
      return null;
    }
    var humanReplies = humanReplies(rootId, inlineComments, botIdentity, writers);
    if (humanReplies.size() != 1) {
      return null;
    }
    return RebuttalContradiction.find(finding, humanReplies.get(0), reviewedCode).orElse(null);
  }

  /**
   * Bodies of the maintainer replies on a thread, oldest first; bot replies are not rebuttals, and
   * neither is a reply from an author without write access ({@link VerifiedWriters#isWriter}) — a
   * fork-PR author cannot supply the rebuttal the decline re-check reads.
   */
  private static List<String> humanReplies(
      Long rootId,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    return inlineComments.stream()
        .filter(c -> rootId.equals(c.inReplyToId()))
        .filter(c -> c.user() != null && !botIdentity.matches(c.user().login()))
        .filter(c -> writers.isWriter(c.user().login(), c.authorAssociation()))
        .map(GitHubReviewClient.PullRequestComment::body)
        .filter(body -> body != null && !body.isBlank())
        .toList();
  }

  /**
   * Deterministic approve backstop. The bot's own prior findings the model silently dropped — still
   * present in the current diff, carrying no maintainer reply, and not closed by any round —
   * surfaced as synthetic {@code "unresolved"} statuses. Merging these into the result's
   * previous-findings statuses makes the existing APPROVE → COMMENT gate hold over a silently
   * dropped finding and keeps every downstream count and message truthful, without a separate code
   * path.
   *
   * <p>The findings are reconstructed from the persisted prior responses (keyed by repo+PR, so they
   * survive a force-push/rebase), which means the backstop fires even when the model received the
   * previous-findings context but ignored it.
   *
   * <p>It considers <em>all</em> prior rounds, not just the newest. Each round persists only its
   * own new findings; a finding raised in round 1 is referenced in later rounds only via their
   * {@code previous_findings_status}, so a still-open finding the model drops several rounds after
   * raising it would otherwise never be re-checked. The rounds are replayed oldest → newest:
   *
   * <ul>
   *   <li>A round's {@code previous_findings_status} reports on the round immediately before it
   *       (ids are 1-based positions over that round's findings). A {@code resolved}/{@code
   *       justified} verdict there closes the referenced finding, so it is removed from the open
   *       set — this is what keeps the widened scope from re-holding a finding that was
   *       legitimately addressed in an intermediate round (the "block any prior finding"
   *       over-strictness explicitly rejected).
   *   <li>Findings carried across rounds are deduplicated by content (file + line + title), so the
   *       same finding raised at one location is held at most once, while two distinct findings at
   *       different lines are never collapsed into one.
   *   <li>The current round reports on the newest prior round; a finding it accounted for with a
   *       <em>recognized</em> verdict (resolved / justified / unresolved, {@link
   *       #isRecognizedStatus}) is dropped — resolved/justified means addressed, and a reported
   *       {@code unresolved} is already held by the model gate ({@link #unresolvedFindings} +
   *       {@link #hasUnresolved}), so reconstructing it here would double-count. An
   *       <em>unrecognized</em> verdict is not an accounting, so the backstop still holds it — a
   *       malformed status string must not sneak a still-open finding past the APPROVE gate.
   *   <li>Presence is judged by {@link DiffLineResolver#isFindingPresent} against each finding's
   *       persisted {@code suggestion_old} anchor, so a still-open finding survives line drift and
   *       a fixed one is not kept alive by surviving context.
   * </ul>
   *
   * <p>These statuses reach the APPROVE gate. The verdict path also counts the held findings among
   * the outstanding ones, as it counts the model's own {@code unresolved} ones (#948): the summary
   * lists them as still present at their severity, so a held CRITICAL requests changes. A
   * maintainer reply on the thread settles the hold (the human is engaged; defer to them, matching
   * {@link #dropRepliedDuplicates}) unless it is a lone decline that does not hold up ({@link
   * #heldPreviousFindings(List, List, ReplyThreads, List, DiffLineResolver, Map, Supplier)}), as
   * does the model marking the finding resolved/justified, as does an {@code @thrillhousebot
   * resolved} comment naming the finding on the PR conversation — the hatch for a finding that has
   * no thread to reply on ({@link #clearedInConversation}).
   *
   * @param priorAiResponseJsons every completed prior round's persisted AI response, newest first
   *     (as {@link
   *     dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSessionPersistence#findAllPriorAiResponseJsons}
   *     returns them)
   * @param currentStatuses the current round's {@code previous_findings_status} (reports on the
   *     newest prior round)
   */
  public List<ReviewResult.PreviousFindingStatus> unreportedUnresolvedStatuses(
      List<String> priorAiResponseJsons,
      List<ReviewResponse.PreviousFindingStatus> currentStatuses,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      DiffLineResolver lineResolver,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    return unreportedUnresolvedStatusesFromParsed(
        parsePreviousResponses(priorAiResponseJsons),
        currentStatuses,
        inlineComments,
        lineResolver,
        botIdentity,
        writers);
  }

  /**
   * Same as the JSON overload, using prior responses already deserialized for this review so each
   * persisted round is not re-parsed. Rename-blind overload; the verdict path uses the {@code
   * renameTargets} variant below.
   */
  public List<ReviewResult.PreviousFindingStatus> unreportedUnresolvedStatusesFromParsed(
      List<ReviewResponse> priorAiResponses,
      List<ReviewResponse.PreviousFindingStatus> currentStatuses,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      DiffLineResolver lineResolver,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    return unreportedUnresolvedStatusesFromParsed(
        priorAiResponses,
        currentStatuses,
        inlineComments,
        lineResolver,
        botIdentity,
        writers,
        Map.of());
  }

  /**
   * Rename-aware variant used by the review verdict path. A still-present finding whose file was
   * renamed-and-edited lives at {@code renameTargets.get(finding.file())} in the current diff, not
   * at its pre-rename path; {@link #supersedeVanished}/{@link #addUnreportedVanished} already map
   * through {@code renameTargets}, so the backstop's presence check must too — otherwise a finding
   * moved by a rename escapes both gates and sails past APPROVE (F5 — the sibling defect of F2,
   * where one of two paths got the guard and the twin did not).
   */
  public List<ReviewResult.PreviousFindingStatus> unreportedUnresolvedStatusesFromParsed(
      List<ReviewResponse> priorAiResponses,
      List<ReviewResponse.PreviousFindingStatus> currentStatuses,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      DiffLineResolver lineResolver,
      BotIdentity botIdentity,
      VerifiedWriters writers,
      Map<String, String> renameTargets) {
    return unresolvedHolds(
        heldPreviousFindings(
            priorAiResponses,
            currentStatuses,
            new ReplyThreads(inlineComments, botIdentity, writers),
            ConversationComments.NONE,
            lineResolver,
            renameTargets,
            null));
  }

  /**
   * Conversation-aware variant. A finding that never posted inline ({@link Finding#postsInline})
   * has no thread for the reply hatch to reach, so its only maintainer-driven escape is an {@code
   * @thrillhousebot resolved} comment on the PR conversation ({@link #clearedInConversation});
   * without it the backstop holds such a finding every round with no action able to clear it
   * (#548). Rename-blind, like the overload without the conversation.
   */
  List<ReviewResult.PreviousFindingStatus> unreportedUnresolvedStatusesFromParsed(
      List<ReviewResponse> priorAiResponses,
      List<ReviewResponse.PreviousFindingStatus> currentStatuses,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      ConversationComments conversation,
      DiffLineResolver lineResolver,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    return unresolvedHolds(
        heldPreviousFindings(
            priorAiResponses,
            currentStatuses,
            new ReplyThreads(inlineComments, botIdentity, writers),
            conversation,
            lineResolver,
            Map.of(),
            null));
  }

  /** The {@code unresolved} statuses among the backstop's entries: the findings it holds open. */
  private static List<ReviewResult.PreviousFindingStatus> unresolvedHolds(List<HeldPrevious> held) {
    return held.stream()
        .map(HeldPrevious::status)
        .filter(status -> STATUS_UNRESOLVED.equals(status.status()))
        .toList();
  }

  /**
   * A prior finding the backstop holds open, with the status it contributes to the verdict. The
   * status alone is enough for the APPROVE gate and the counts, but its id is relative to the round
   * that raised the finding, so it cannot be mapped back to a finding once the rounds are merged;
   * the summary, which lists every finding still open (#917), needs the finding itself.
   */
  public record HeldPrevious(
      ReviewResult.PreviousFindingStatus status, ReviewResponse.Finding finding) {

    /** Whether this entry holds its finding open, as opposed to a decline that stands (#947). */
    public boolean holdsOpen() {
      return STATUS_UNRESOLVED.equals(status.status());
    }
  }

  /**
   * The id of a backstop status that names no finding of the effective previous round (#947). Ids
   * start at 1, so every consumer that maps an id onto that round skips it.
   */
  public static final int EARLIER_ROUND_ID = 0;

  /**
   * Note on the {@code justified} status of an earlier round's finding a maintainer answered on its
   * thread (#947). The reply is not classified: whatever it says — a decline, a deferral, a
   * question — the backstop defers to the human who engaged, as it always has, unless it is a lone
   * decline that does not hold up. So the note states only that the reply settled it.
   */
  static final String STANDING_DECLINE_NOTE =
      "Raised in an earlier review and answered by a maintainer on its review thread; the reply"
          + " settles it.";

  /**
   * Note on the {@code resolved} status of an earlier round's finding whose flagged code is still
   * in the diff but whose suggested change now is too ({@link #suggestedFixLanded}, #1066).
   */
  static final String FIX_LANDED_NOTE =
      "Raised in an earlier review; the change it suggested is now in the diff.";

  /**
   * The fewest non-whitespace characters one line of a suggested fix needs before its presence is
   * evidence the fix landed: a lone brace or {@code return;} is in many diffs for other reasons.
   */
  static final int MIN_FIX_LINE_CHARS = 12;

  /**
   * Note on the {@code resolved} status of a finding whose flagged code left the diff while the
   * replacement it suggested is now in its file ({@link #replacementLanded}, #1319).
   */
  static final String REPLACEMENT_LANDED_NOTE =
      "Its flagged code left the diff, and the change it suggested is now in the file.";

  /**
   * Note on the {@code resolved} status of an earlier round's finding this round's model reported
   * resolved (#1319). The model is asked about one whose file changed since the round that raised
   * it, whose change is not known, that names a file that changed, or whose quoted claim the PR
   * description dropped (#1701), so the note names none of these.
   */
  static final String MODEL_RESOLVED_NOTE =
      "Raised in an earlier review; reported resolved in this review.";

  /** Note on the {@code unresolved} status of a finding the backstop holds without a reply. */
  static final String HELD_NOTE =
      "Flagged in an earlier round and still present; not addressed in this revision.";

  /**
   * The backstop over every earlier round, as the verdict path runs it: each still-present prior
   * finding no round accounted for, as an {@code unresolved} hold, and each one a maintainer
   * declined on its review thread, as the decline's outcome (#947).
   *
   * <p>A finding raised in a round older than the effective previous one has no id this round's
   * model can report on: once a maintainer replies on its thread, the prompt lists it as answered
   * and asks the model to leave it out of {@code previous_findings_status}. Nothing weighed the
   * reply, and the finding left the open set with no status at all — not still present, not
   * justified — whether or not the decline held. The reply is weighed here instead, under the rule
   * {@link #recheckDeclines} applies to the effective previous round's declines: a lone decline
   * whose premise the reviewed code contradicts, or whose "this cannot run concurrently" premise no
   * review weighed ({@link RebuttalContradiction#unconfirmedPremise}), stays held for one more
   * round with a note saying why; any other reply, or a second one, is a decline that stands and is
   * reported {@code justified}. Either way the finding is accounted for.
   *
   * <p>A standing decline's status carries id {@link #EARLIER_ROUND_ID}: its round-relative id
   * would name an unrelated finding of the effective previous round to everything keyed by id, so
   * it names none. It still counts as "Justified", and it carries the finding and the root of the
   * thread the decline was written on ({@link ReviewResult.EarlierRound}), found by the finding's
   * marker and own content, so the thread is resolved and the decline offered to the learnings
   * capture through that thread rather than through an id (#958).
   *
   * <p>This is the same computation as {@link #unreportedUnresolvedStatusesFromParsed}, keeping the
   * held finding beside each status so the verdict path can render what it holds, not only count it
   * (#917).
   *
   * @param reviewedCode the diff text the review call saw, or {@code null} when there is none to
   *     re-check against, in which case a decline on an earlier round's thread stands; read at most
   *     once per decline
   */
  List<HeldPrevious> heldPreviousFindings(
      List<ReviewResponse> priorAiResponses,
      List<ReviewResponse.PreviousFindingStatus> currentStatuses,
      ReplyThreads threads,
      ConversationComments conversation,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets,
      Supplier<String> reviewedCode) {
    return heldOverRounds(
        priorAiResponses,
        currentStatuses,
        new BackstopInputs(
            threads.inlineComments(),
            conversation,
            lineResolver,
            threads.botIdentity(),
            threads.writers(),
            renameTargets,
            reviewedCode,
            Set.of(),
            Set.of(),
            CLOSES_NONE));
  }

  /**
   * {@link #heldPreviousFindings(List, List, ReplyThreads, List, DiffLineResolver, Map, Supplier)}
   * over what the review context {@code ctx} read, with {@code standIns} also closing an open
   * finding no maintainer answered that reports a secret on lines that assign only an interpolation
   * or a placeholder (#1631). It is given the finding and the position of the round that raised it
   * among the prior rounds, newest first ({@link SecurityScan#reportsCarriedStandInSecret}). It
   * closes nothing when the inline comments were not read in full ({@link
   * InlineComments#complete}).
   */
  List<HeldPrevious> heldPreviousFindings(
      ReviewContextLoader.ReviewContext ctx,
      List<ReviewResponse.PreviousFindingStatus> currentStatuses,
      BotIdentity botIdentity,
      Map<String, String> renameTargets,
      Supplier<String> reviewedCode,
      BiPredicate<ReviewResponse.Finding, Integer> standIns) {
    return heldOverRounds(
        ctx.priorAiResponses(),
        currentStatuses,
        new BackstopInputs(
            ctx.inlineComments(),
            ConversationComments.of(ctx, botIdentity),
            ctx.lineResolver(),
            botIdentity,
            ctx.verifiedWriters(),
            renameTargets,
            reviewedCode,
            Set.of(),
            Set.of(),
            ctx.inlineCommentsRead().complete() ? standIns : CLOSES_NONE));
  }

  /** The stand-in test that closes nothing. */
  private static final BiPredicate<ReviewResponse.Finding, Integer> CLOSES_NONE =
      (finding, round) -> false;

  /**
   * The backstop's entries over the stored rounds, with what {@code in} reads; the two sets this
   * round's statuses decide are filled in here ({@link BackstopInputs#withRound}).
   */
  private List<HeldPrevious> heldOverRounds(
      List<ReviewResponse> priorAiResponses,
      List<ReviewResponse.PreviousFindingStatus> currentStatuses,
      BackstopInputs in) {
    if (priorAiResponses == null || priorAiResponses.isEmpty() || in.lineResolver() == null) {
      return List.of();
    }
    var chrono = toChronological(priorAiResponses);
    var replay = replayRounds(chrono);
    // A superseded status is not an accounting the backstop trusts while the code is present, so
    // closeReported keeps such a finding; once its code is gone the round's own status already
    // counts it, and a second "superseded" would count it twice.
    var supersededThisRound =
        reportedKeys(replay.reportedRound(), currentStatuses, STATUS_SUPERSEDED);
    closeReported(replay.open(), replay.reportedRound(), currentStatuses);
    withoutReplacedByLaterRounds(
        replay.open(), chrono, new PostedThreads(in.inlineComments(), in.botIdentity())::holds);
    return heldEntries(
        replay.open().values(),
        sharedAcrossRounds(priorAiResponses),
        in.withRound(supersededThisRound, earlierRoundResolutionKeys(currentStatuses)));
  }

  /**
   * The keys of the older rounds' findings this round's model reported {@code resolved} (#1319):
   * the statuses {@link PriorListing#earlierRoundResolutions} moved to {@link #EARLIER_ROUND_ID},
   * each carrying its finding's key. The screen already held each to the code ({@link
   * ModelStatusScreen}).
   */
  private static Set<String> earlierRoundResolutionKeys(
      List<ReviewResponse.PreviousFindingStatus> statuses) {
    var keys = new HashSet<String>();
    if (statuses == null) {
      return keys;
    }
    for (var status : statuses) {
      if (status.id() == EARLIER_ROUND_ID
          && STATUS_RESOLVED.equalsIgnoreCase(status.status())
          && status.key() != null) {
        keys.add(status.key());
      }
    }
    return keys;
  }

  /**
   * The {@link #findingKey}s of {@code reportedRound}'s findings a status of {@code status} names.
   */
  private static Set<String> reportedKeys(
      List<ReviewResponse.Finding> reportedRound,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      String status) {
    var keys = new HashSet<String>();
    if (statuses == null) {
      return keys;
    }
    for (var reported : statuses) {
      var id = reported.id();
      if (status.equalsIgnoreCase(reported.status()) && id >= 1 && id <= reportedRound.size()) {
        keys.add(findingKey(reportedRound.get(id - 1)));
      }
    }
    return keys;
  }

  /**
   * What {@link #heldEntries} reads besides the open findings themselves.
   *
   * @param standIns whether an open finding no maintainer answered is closed by the stand-in rule,
   *     given the finding and the position of the round that raised it (#1631)
   */
  private record BackstopInputs(
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      ConversationComments conversation,
      DiffLineResolver lineResolver,
      BotIdentity botIdentity,
      VerifiedWriters writers,
      Map<String, String> renameTargets,
      Supplier<String> reviewedCode,
      Set<String> supersededThisRound,
      Set<String> modelResolvedKeys,
      BiPredicate<ReviewResponse.Finding, Integer> standIns) {

    /** These inputs with the two sets this round's statuses decide. */
    BackstopInputs withRound(Set<String> supersededThisRound, Set<String> modelResolvedKeys) {
      return new BackstopInputs(
          inlineComments,
          conversation,
          lineResolver,
          botIdentity,
          writers,
          renameTargets,
          reviewedCode,
          supersededThisRound,
          modelResolvedKeys,
          standIns);
    }
  }

  /**
   * {@code statuses} without the {@code unresolved} entries that name no finding: an id outside the
   * previous round, or an id an earlier entry already reported {@code unresolved}. Every other
   * entry is kept as it is, in order.
   *
   * <p>The "Still present" count, the review body's unresolved line and the delta comment count
   * these statuses, while the summary lists one finding per distinct in-range id ({@link
   * #stillOpenFindings}); a phantom entry made the count exceed the list beside it (#934). Dropping
   * one cannot let APPROVE past an open finding: a previous finding the model did not report under
   * its own id is held by the backstop ({@link #heldPreviousFindings}). With no previous findings
   * to map ids onto there is nothing to tell a phantom from, so the statuses are returned
   * unchanged. They hold nothing there either: the status screen ({@link ModelStatusScreen}) has
   * already dropped every status that names no listed finding. When that is because no stored round
   * could be read, the verdict is held by {@link
   * ReviewContextLoader.ReviewContext#priorRoundsUnreadable()} instead.
   *
   * @param previous the effective previous round's findings, the id space of {@code statuses}
   */
  public static List<ReviewResponse.PreviousFindingStatus> withoutPhantomUnresolved(
      List<ReviewResponse.Finding> previous, List<ReviewResponse.PreviousFindingStatus> statuses) {
    if (previous.isEmpty()) {
      return statuses;
    }
    var seen = new HashSet<Integer>();
    var kept = new ArrayList<ReviewResponse.PreviousFindingStatus>(statuses.size());
    for (var status : statuses) {
      var id = status.id();
      if (!STATUS_UNRESOLVED.equalsIgnoreCase(status.status())
          || (id >= 1 && id <= previous.size() && seen.add(id))) {
        kept.add(status);
      }
    }
    return kept.size() == statuses.size() ? statuses : kept;
  }

  /**
   * Every prior finding still open after this round, as the summary edited in place must list them
   * (#917): the effective previous round's findings this round reports {@code unresolved} (after
   * the supersede, decline re-check and conversation-clear passes rewrote the statuses), then the
   * findings the backstop holds from any earlier round. A finding the round resolved, a maintainer
   * declined or cleared, or whose code left the diff is in neither list, so it leaves the summary.
   *
   * <p>The list is the still-open set by identity, one entry per status that holds a finding open:
   * a distinct in-range id the model reports {@code unresolved}, and each backstop hold. Nothing is
   * dropped for resembling another entry. The "Still present" count is taken over those same
   * statuses, and a similarity pass here — two findings on one line, a critical whose text overlaps
   * a low — made the summary's counts and Key Findings lose an open finding the count still named,
   * sometimes the more severe one (#934). The two sources cannot name one finding twice: the
   * backstop drops every finding the round reported on before it holds anything ({@link
   * #closeReported}). A finding the round re-raised is folded into the round's own entry where the
   * summary merges the two sets ({@code PrSummaryGenerator#currentState}), by exact identity. Model
   * ids outside the previous round name no finding and are skipped, as {@link #unresolvedFindings}
   * skips them.
   *
   * @param previous the effective previous round's findings, the id space of {@code statuses}
   * @param statuses the round's effective {@code previous_findings_status}
   * @param held the backstop's entries ({@link #heldPreviousFindings}); a decline that stands is
   *     not open and is skipped
   */
  public static List<Finding> stillOpenFindings(
      List<ReviewResponse.Finding> previous,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      List<HeldPrevious> held) {
    return stillOpenFindings(previous, statuses, held, Map.of());
  }

  /**
   * As {@link #stillOpenFindings(List, List, List)}, listing each item this round replaced ({@code
   * replacedNow}, {@link #replacedThisRound}) as its replacement (#969). The summary folds an entry
   * equal to one of the round's findings into it ({@code PrSummaryGenerator#currentState}), so the
   * replacement is listed and counted once, marked open since an earlier review, and the "Still
   * present" count still matches the list.
   */
  public static List<Finding> stillOpenFindings(
      List<ReviewResponse.Finding> previous,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      List<HeldPrevious> held,
      Map<ReviewResponse.Finding, ReviewResponse.Finding> replacedNow) {
    var unresolvedIds =
        statuses.stream()
            .filter(status -> STATUS_UNRESOLVED.equalsIgnoreCase(status.status()))
            .map(ReviewResponse.PreviousFindingStatus::id)
            .filter(id -> id >= 1 && id <= previous.size())
            .collect(Collectors.toCollection(TreeSet::new));
    return Stream.concat(
            unresolvedIds.stream().map(id -> previous.get(id - 1)),
            held.stream().filter(HeldPrevious::holdsOpen).map(HeldPrevious::finding))
        .map(finding -> replacedNow.getOrDefault(finding, finding))
        .map(Finding::fromAiResponse)
        .toList();
  }

  /**
   * Parses the persisted (newest-first) responses into oldest → newest order, so each round's
   * {@code previous_findings_status} (which reports on the round immediately before it) can close
   * the findings it addressed.
   */
  private static List<ReviewResponse> toChronological(List<ReviewResponse> priorAiResponses) {
    var chrono = new ArrayList<ReviewResponse>(priorAiResponses.size());
    for (var i = priorAiResponses.size() - 1; i >= 0; i--) {
      chrono.add(priorAiResponses.get(i));
    }
    return chrono;
  }

  /**
   * The prior findings no later round closed, keyed by content (a finding carried across rounds is
   * kept at most once, in insertion order), and the round the current one reports on, after
   * replaying every prior round oldest → newest. Each round closes what its own status block marked
   * resolved or justified on the round it reported on; the current round's statuses are left to the
   * caller, which decides what counts as accounting for a finding.
   *
   * <p>The round a {@code previous_findings_status} block reports on is the newest <em>earlier</em>
   * round that actually raised findings, not simply the round before it. A round that found nothing
   * exposes no ids to reference, so the next round is shown — and reports on — the last round that
   * did. Pairing a status block with an empty round instead left every id unmappable, so nothing
   * ever closed and the held set drifted upward with each further round (#455).
   */
  private static RoundReplay replayRounds(List<ReviewResponse> chrono) {
    var open = new LinkedHashMap<String, OpenFinding>();
    var reportedRound = List.<ReviewResponse.Finding>of();
    for (var r = 0; r < chrono.size(); r++) {
      var round = chrono.get(r);
      closeAddressed(open, reportedRound, round.previousFindingsStatus());
      closeEarlierRound(open, round.closedEarlierRound());
      addOpenFindings(open, raisedIn(round), r, chrono.size() - 1 - r);
      if (!round.findings().isEmpty()) {
        reportedRound = round.findings();
      }
    }
    return new RoundReplay(open, reportedRound);
  }

  /**
   * The findings {@code round} opened: its own, or those a round that was not stored opened in its
   * place (#1437, {@link UnrecordedFindings}). A round holds one kind or the other.
   */
  private static List<ReviewResponse.Finding> raisedIn(ReviewResponse round) {
    return round.findings().isEmpty() ? round.unrecordedFindings() : round.findings();
  }

  /**
   * Whether {@code open} was opened by a round that was not stored. The effective previous round
   * may hold a copy of it a later round closed, which the prompt does not show, so it is listed as
   * an older round's finding is.
   */
  private static boolean isUnrecorded(List<ReviewResponse> priorAiResponses, OpenFinding open) {
    return !priorAiResponses.get(open.priorRound()).unrecordedFindings().isEmpty();
  }

  /**
   * Removes the findings of older rounds a round recorded as closed ({@link
   * ReviewResponse#closedEarlierRound}): their code left the diff or a maintainer cleared them, and
   * that round resolved their threads and named them, so no later round closes or names them again
   * (#1066).
   */
  private static void closeEarlierRound(
      Map<String, OpenFinding> open, List<ReviewResponse.Finding> closed) {
    // A finding with no file has no key and was never in the open set; removing null is a no-op.
    closed.forEach(finding -> open.remove(findingKey(finding)));
  }

  /** What {@link #replayRounds} leaves: the open set and the round the current one reports on. */
  private record RoundReplay(
      Map<String, OpenFinding> open, List<ReviewResponse.Finding> reportedRound) {}

  /**
   * The findings raised in rounds <em>older</em> than the effective previous round that no later
   * round closed, whose code is still in the diff, and that are posted on a review thread of their
   * own (#939).
   *
   * <p>A follow-up round is shown one round's findings by number — the newest round that raised any
   * ({@link #effectivePreviousFindings}). Once a follow-up raises even one new finding, it becomes
   * that round, and every finding the rounds before it left open drops out of the numbered list,
   * out of the security scan's "already raised" set, and out of the prompt, unless a maintainer
   * happened to reply on it. The next review then sees those findings as never reported and raises
   * them again, each on a new thread beside the one still open. This set is what the prompt and the
   * scan use to keep them reported once, and {@link #withoutOpenThreadDuplicates} applies the same
   * three conditions to every round.
   *
   * <p>A finding whose code left the diff is not in the set: a defect that moved may be raised
   * again at its new location, where the old thread no longer points. Nor is one with no thread of
   * its own — a summary-only finding, or one GitHub refused to thread — located as {@link
   * #rootCommentId} locates it: a re-raise of it is the only way it can still get a thread, so
   * nothing may tell the model or the scan it is already posted.
   *
   * @param priorAiResponses every completed prior round's parsed response, newest first
   */
  public static List<ReviewResponse.Finding> openEarlierRoundFindings(
      List<ReviewResponse> priorAiResponses,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity) {
    if (priorAiResponses == null || lineResolver == null) {
      return List.of();
    }
    return openEarlierRounds(
            replayRounds(toChronological(priorAiResponses)),
            priorAiResponses,
            lineResolver,
            renameTargets,
            new ReplyThreads(inlineComments, botIdentity, VerifiedWriters.none()))
        .map(OpenFinding::finding)
        .toList();
  }

  /**
   * {@link #openEarlierRoundFindings(List, DiffLineResolver, Map, List, BotIdentity)}, less those
   * that would not account for a finding of this round that repeats them ({@link #isAccountedFor}):
   * what the security scan does not raise again.
   *
   * @param statuses this round's statuses, screened
   * @param standIns as {@link #withoutOpenThreadDuplicates(ReviewResponse,
   *     ReviewContextLoader.ReviewContext, DiffLineResolver, BotIdentity, BiPredicate)} takes it
   */
  static List<ReviewResponse.Finding> openEarlierRoundFindings(
      ReviewContextLoader.ReviewContext ctx,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      Map<String, String> renameTargets,
      BotIdentity botIdentity,
      BiPredicate<ReviewResponse.Finding, Integer> standIns) {
    var chrono = toChronological(ctx.priorAiResponses());
    var replay = replayRounds(chrono);
    var resolved = resolvedThisRound(replay.reportedRound(), statuses);
    var in = thisRound(ctx, ctx.lineResolver(), renameTargets, botIdentity, standIns, resolved);
    var history = StoredHistory.of(chrono, replay, statuses, in);
    return openEarlierRounds(
            replay,
            ctx.priorAiResponses(),
            in.lineResolver(),
            in.renameTargets(),
            new ReplyThreads(in.inlineComments(), botIdentity, in.writers()))
        .filter(prior -> isAccountedFor(prior.finding(), List.of(prior), history))
        .map(OpenFinding::finding)
        .toList();
  }

  private static Stream<OpenFinding> openEarlierRounds(
      RoundReplay replay,
      List<ReviewResponse> priorAiResponses,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets,
      ReplyThreads threads) {
    var effective = new HashSet<String>();
    replay.reportedRound().forEach(finding -> effective.add(findingKey(finding)));
    return replay.open().entrySet().stream()
        .filter(
            entry ->
                !effective.contains(entry.getKey())
                    || isUnrecorded(priorAiResponses, entry.getValue()))
        .map(Map.Entry::getValue)
        .filter(
            prior ->
                rootCommentId(
                        prior.finding(),
                        prior.id(),
                        threads.inlineComments(),
                        threads.botIdentity())
                    != null)
        .filter(prior -> isStillOpen(prior, lineResolver, renameTargets));
  }

  /**
   * The prior findings a later round recorded {@code justified} — a maintainer's decline the round
   * that reported on it accepted — oldest first (#982). Each round's {@code
   * previous_findings_status} is paired with the round it reported on, as {@link #replayRounds}
   * pairs them. The deterministic security scan reads this list: its findings are not model output,
   * so without it a decline lasts one round and the scan raises the finding again on the next.
   *
   * <p>The persisted status is the one read: the round's final status (#1409), after the verdict
   * applied a decline written on the PR conversation, re-checked a decline, or applied an {@code
   * @thrillhousebot resolved} clear. A round stored before #1409 holds the model's report instead,
   * so there a finding the verdict closed stays {@code unresolved} and the scan keeps tracking it.
   *
   * @param priorAiResponses every completed prior round's parsed response, newest first
   */
  public static List<ReviewResponse.Finding> justifiedPriorFindings(
      List<ReviewResponse> priorAiResponses) {
    return justifiedPriorFindings(priorAiResponses, status -> true);
  }

  /** {@link #justifiedPriorFindings(List)} by the statuses {@code which} takes alone. */
  private static List<ReviewResponse.Finding> justifiedPriorFindings(
      List<ReviewResponse> priorAiResponses,
      Predicate<ReviewResponse.PreviousFindingStatus> which) {
    var justified = new ArrayList<ReviewResponse.Finding>();
    var reportedRound = List.<ReviewResponse.Finding>of();
    for (var round : toChronological(priorAiResponses)) {
      for (var status : round.previousFindingsStatus()) {
        var id = status.id();
        if (STATUS_JUSTIFIED.equalsIgnoreCase(status.status())
            && which.test(status)
            && id >= 1
            && id <= reportedRound.size()) {
          justified.add(reportedRound.get(id - 1));
        }
      }
      if (!round.findings().isEmpty()) {
        reportedRound = round.findings();
      }
    }
    return justified;
  }

  /**
   * The findings the newest prior round recorded justified: {@link #justifiedPriorFindings} limited
   * to the statuses that round wrote. A decline older than that round has been reviewed past at
   * least once, so nothing ties it to the head this review sees (#982).
   */
  public static List<ReviewResponse.Finding> justifiedByLatestRound(
      List<ReviewResponse> priorAiResponses) {
    var chrono = toChronological(priorAiResponses);
    if (chrono.isEmpty()) {
      return List.of();
    }
    var reportedRound = List.<ReviewResponse.Finding>of();
    for (var round : chrono.subList(0, chrono.size() - 1)) {
      if (!round.findings().isEmpty()) {
        reportedRound = round.findings();
      }
    }
    var justified = new ArrayList<ReviewResponse.Finding>();
    for (var status : chrono.getLast().previousFindingsStatus()) {
      var id = status.id();
      if (STATUS_JUSTIFIED.equalsIgnoreCase(status.status())
          && id >= 1
          && id <= reportedRound.size()) {
        justified.add(reportedRound.get(id - 1));
      }
    }
    return justified;
  }

  /**
   * How far from an earlier finding a reworded MEDIUM or LOW copy of it is still taken for a repeat
   * on shared content alone: three times {@link #DUPLICATE_LINE_TOLERANCE}. The value is a
   * judgement, not derived from data: on the corpus the guard drops the same single repeat of the
   * 167 posted follow-up findings at every window from none to unbounded. What it trades is how
   * many threads a defect the model keeps rewording can get against how far away a different defect
   * in the same file can be mistaken for a repeat.
   */
  static final int REPEAT_WINDOW = 3 * DUPLICATE_LINE_TOLERANCE;

  /**
   * Whether {@code finding} is certainly {@code prior} raised again, the test for dropping a new
   * finding without posting it: because {@code prior} is open on its thread ({@link
   * #duplicatesOpenThread}), or a maintainer answered it ({@link #findRepliedDuplicate}) or cleared
   * it ({@link #findClearedDuplicate}). A drop cannot be seen or undone on the pull request, so how
   * much resemblance it takes depends on what a mistake would cost:
   *
   * <ul>
   *   <li>a finding rated HIGH or CRITICAL is a repeat only by identity ({@link
   *       #isSameByIdentity}), never by resemblance. Two different blocking defects read alike in
   *       every way a text measure can see: "Missing authorization check before issuing the refund"
   *       and "Missing idempotency check before issuing the refund", two lines apart, differ by one
   *       noun, and the descriptions of two defects in one file overlap as much as two wordings of
   *       one ({@code promote_next} and {@code position()} in ThrillhouseBot-test#298). The rule
   *       goes by the grade, not by whether the finding blocks under the configured mode, so it
   *       does not change with the mode;
   *   <li>a finding rated MEDIUM or LOW is a repeat when {@link #isSameFinding} holds within {@link
   *       #REPEAT_WINDOW} lines, and beyond that only when {@link DefectIdentity#sameDefect} holds
   *       too. Inside the window a similar title within {@link #DUPLICATE_LINE_TOLERANCE} lines, or
   *       enough shared content, is the model rewording a finding it raises again
   *       (ThrillhouseBot-test#146); beyond it the overlap arm alone also reads a fetch that reads
   *       one page as the size limit never enforced 23 lines away (ThrillhouseBot-test#292). Either
   *       way, the title must be similar within {@link #DUPLICATE_LINE_TOLERANCE} lines or the
   *       content shared as {@link FindingDeduplicator#sharesContent} counts it ({@link
   *       #sharesWordsOrTitle}, #1771): content words when both findings have at least {@link
   *       FindingDeduplicator#MIN_CONTENT_TOKENS} of them, every token when neither has, and never
   *       when only one has. A short description shares its function words with any long one, and
   *       that is how the cooldown hardcoded to 300 seconds, sharing 6 of its 21 content words
   *       (0.29), read as the placeholder webhook two lines up (ThrillhouseBot-test#296). Two
   *       different MEDIUM or LOW findings inside the window that share enough content words, or
   *       two short ones that share enough tokens, are still taken for one.
   * </ul>
   *
   * <p>The cost is accepted and it is not bounded: a blocking-grade defect the model raises again
   * in new words gets a thread for every wording, since no two wordings are identical. A second
   * thread can be seen and answered; a dropped blocker cannot. What keeps the model from rewording
   * an open finding in the first place is the prompt, which lists every open thread as not to be
   * raised again.
   */
  static boolean isRepeat(ReviewResponse.Finding finding, ReviewResponse.Finding prior) {
    return switch (RiskLevel.fromString(finding.risk())) {
      case CRITICAL, HIGH -> isSameByIdentity(finding, prior);
      case MEDIUM, LOW ->
          isSameFinding(finding, prior)
              && sharesWordsOrTitle(finding, prior)
              && (Math.abs(finding.line() - prior.line()) <= REPEAT_WINDOW
                  || DefectIdentity.sameDefect(finding, prior));
    };
  }

  /**
   * The resemblance a MEDIUM or LOW drop takes beyond {@link #isSameFinding}'s vetoes: a similar
   * title within {@link #DUPLICATE_LINE_TOLERANCE} lines, as there, or shared content as {@link
   * FindingDeduplicator#sharesContent} counts it (#1771), where {@link #isSameFinding} counts every
   * token. The token count stays for the passes that only list or recall a finding; a drop is the
   * one that cannot be seen.
   */
  private static boolean sharesWordsOrTitle(
      ReviewResponse.Finding finding, ReviewResponse.Finding prior) {
    return similarTitleNearby(finding, prior) || FindingDeduplicator.sharesContent(finding, prior);
  }

  /**
   * Whether two findings on one file are one finding by identity. Either the same title, the same
   * words in the same order once case and punctuation are set aside, within {@link
   * #DUPLICATE_LINE_TOLERANCE} lines. Or the quoted code as a confirmation of the tolerant test:
   * {@link #isSameFinding} holds, with every guard it has, the two are within {@link
   * #REPEAT_WINDOW} lines, and both quote a line of code under titles that agree ({@link
   * DefectIdentity#sharesAnchor}).
   *
   * <p>A shared quoted line is never enough alone, and never across the file. A finding that
   * carries no {@code suggestion_old} is given the text of its own line before the guards run, so
   * two findings on one line always quote the same code, and so do two on lines that read the same
   * anywhere in the file (a {@code catch (IOException e)} line): an exception swallowed in {@code
   * loadConfig} and another in {@code saveConfig}, 80 lines apart, are two defects.
   */
  static boolean isSameByIdentity(ReviewResponse.Finding finding, ReviewResponse.Finding prior) {
    if (!FilePaths.same(finding.file(), prior.file())) {
      return false;
    }
    var title = titleWords(finding.title());
    if (!title.isEmpty()
        && title.equals(titleWords(prior.title()))
        && Math.abs(finding.line() - prior.line()) <= DUPLICATE_LINE_TOLERANCE) {
      return true;
    }
    return isSameFinding(finding, prior)
        && Math.abs(finding.line() - prior.line()) <= REPEAT_WINDOW
        && DefectIdentity.sharesAnchor(
            Finding.fromAiResponse(finding), Finding.fromAiResponse(prior));
  }

  /**
   * Whether {@code rejected}, a claim the verifier threw out on this head, is {@code finding}
   * itself: a finding carried from an earlier run that no call of this review got. A model anchors
   * one claim at another line from round to round, so the rejected copy can sit anywhere in the
   * file, and the line settles nothing. It is the finding itself when it is a {@link #isRepeat
   * repeat} of it, as for every other drop, or when it has both the finding's title and its
   * description, word for word once case and punctuation are set aside.
   *
   * <p>Either of the two alone is not enough to drop a finding nothing else will look at: see
   * {@link #mayBeOwnRejection}.
   */
  static boolean isOwnRejection(ReviewResponse.Finding finding, ReviewResponse.Finding rejected) {
    return isRepeat(finding, rejected)
        || (FilePaths.same(finding.file(), rejected.file())
            && sameWords(finding.title(), rejected.title())
            && sameWords(finding.description(), rejected.description()));
  }

  /**
   * Whether {@code rejected} may be {@code finding} itself without it being settled: it has the
   * finding's title or its description, word for word, anywhere in the file. That is how a
   * finding's own rejected copy reads when the model reworded the other half, and it is also how
   * another finding reads that shares a generic title ("Missing null check" twice in one file) or a
   * description. Nothing in the two texts tells these apart, so the match decides no drop: the
   * caller stops treating the finding as verified and lists it as not confirmed.
   */
  static boolean mayBeOwnRejection(
      ReviewResponse.Finding finding, ReviewResponse.Finding rejected) {
    return FilePaths.same(finding.file(), rejected.file())
        && (sameWords(finding.title(), rejected.title())
            || sameWords(finding.description(), rejected.description()));
  }

  /** Whether two texts hold the same words in the same order, and hold any. */
  private static boolean sameWords(String text, String other) {
    var words = titleWords(text);
    return !words.isEmpty() && words.equals(titleWords(other));
  }

  /** The words of a title or a text: its runs of letters and digits, lower-cased, in order. */
  private static List<String> titleWords(String title) {
    return title == null
        ? List.of()
        : NOT_A_WORD
            .splitAsStream(title.toLowerCase(Locale.ROOT))
            .filter(word -> !word.isEmpty())
            .toList();
  }

  /** Whether two findings are one stored finding: the same file, line and title. */
  private static boolean sameKey(ReviewResponse.Finding finding, ReviewResponse.Finding other) {
    return PrSummaryGenerator.reRaises(
        Finding.fromAiResponse(finding), Finding.fromAiResponse(other));
  }

  /**
   * Whether a new finding would be a second thread for {@code prior}'s defect (#939). An identical
   * finding ({@link PrSummaryGenerator#reRaises}: the same file, line and title) is always a
   * duplicate.
   *
   * <p>Identity alone does not stop the duplicates this guard exists for: the model rewords a
   * finding it raises again and anchors it a line or two away. So a {@link #isRepeat repeat} of the
   * prior is a duplicate too, but only when it is <em>no more severe</em> than the prior: an
   * escalation, a critical restating an open low, may be a distinct, worse defect, and that one is
   * posted. So is a restatement whose title names other identifiers than the prior's, which is no
   * repeat at all ({@link #isSameFinding}, #961).
   */
  static boolean duplicatesOpenThread(
      ReviewResponse.Finding finding, ReviewResponse.Finding prior) {
    var raised = Finding.fromAiResponse(finding);
    var earlier = Finding.fromAiResponse(prior);
    return PrSummaryGenerator.reRaises(raised, earlier)
        || (isRepeat(finding, prior) && raised.risk().compareTo(earlier.risk()) >= 0);
  }

  /**
   * Deterministic guard against re-posting a finding that already has an open thread (#939): drops
   * a new finding that {@link #duplicatesOpenThread duplicates} a prior finding, from any round,
   * that has its own review thread, that no round closed, and whose code is still in the diff.
   *
   * <p>The prompt tells the model not to raise a prior finding again, and the scan does not raise
   * what it raised before, but both only ever knew the effective previous round. The guard is the
   * one check that looks at every round and at the threads themselves, and it runs on the response
   * the review is about to persist and publish whichever path produced it — a retried call, a
   * salvaged cut, batches, the scan. A re-raise it drops is not lost: the prior finding is counted
   * as open in this same round, by the round's status for it or by the verdict backstop, or a
   * maintainer's answer settles it ({@link #isAccountedFor}, #1890). Otherwise the round would drop
   * a finding and count nothing in its place, and could approve over it.
   *
   * <p>So a prior finding this round marks resolved is not guarded — its thread is about to close,
   * so a finding on the same defect is not a duplicate of an open one. Neither is one whose code
   * left the diff: the old thread points at code that is gone.
   *
   * <p>The thread is located as the approve backstop locates it ({@link #rootCommentId}): the
   * finding's own {@code finding=N} marker in its round with its own title in the header, and the
   * title scan only for pre-marker comments.
   *
   * <p>A prior "Things to double-check" item ({@link #isListedOnly}) has no thread but is still
   * open on the summary, so restating it there again counts one defect twice (#951). A new finding
   * that would itself be listed there and {@link #restatesListed restates} such a prior, or an open
   * threaded one, is dropped the same way: it is the pairing the summary's "Same issue as" note
   * makes, so the note and the counts cannot disagree (#972). One that would post inline is kept: a
   * re-raise is the only way such a finding can get a thread, and the prior copy it restates leaves
   * the open set instead, whatever the two ratings ({@link #replacedPriors}).
   *
   * @param standIns whether the round closes an open finding by the stand-in rule, as the verdict
   *     asks it ({@link #heldPreviousFindings(ReviewContextLoader.ReviewContext, List, BotIdentity,
   *     Map, Supplier, BiPredicate)})
   */
  static ReviewResponse withoutOpenThreadDuplicates(
      ReviewResponse response,
      ReviewContextLoader.ReviewContext ctx,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets,
      BotIdentity botIdentity,
      BiPredicate<ReviewResponse.Finding, Integer> standIns) {
    if (response.findings().isEmpty() || ctx.priorAiResponses().isEmpty()) {
      return response;
    }
    var chrono = toChronological(ctx.priorAiResponses());
    // As the verdict takes them in: a status it discards must not count a finding as open here.
    var statuses = asTheModelMayGive(response.previousFindingsStatus(), botIdentity);
    var replay = replayRounds(chrono);
    var resolved = resolvedThisRound(replay.reportedRound(), statuses);
    var in = thisRound(ctx, lineResolver, renameTargets, botIdentity, standIns, resolved);
    var threaded = new ArrayList<OpenFinding>();
    var listed = new ArrayList<OpenFinding>();
    for (var prior : replay.open().values()) {
      if (rootCommentId(prior.finding(), prior.id(), in.inlineComments(), in.botIdentity())
          != null) {
        threaded.add(prior);
      } else if (isListedOnly(prior.finding())) {
        listed.add(prior);
      }
    }
    var history = StoredHistory.of(chrono, replay, statuses, in);
    var kept = new ArrayList<ReviewResponse.Finding>();
    for (var finding : response.findings()) {
      var repeated =
          Stream.concat(
                  threaded.stream().filter(prior -> duplicatesOpenThread(finding, prior.finding())),
                  isListedOnly(finding)
                      ? Stream.concat(listed.stream(), threaded.stream())
                          .filter(prior -> restatesListed(finding, prior.finding()))
                      : Stream.empty())
              .filter(prior -> isStillOpen(prior, in.lineResolver(), in.renameTargets()))
              .toList();
      if (!isAccountedFor(finding, repeated, history)) {
        kept.add(finding);
        continue;
      }
      var duplicateOf = repeated.getFirst().finding();
      Log.infof(
          "Dropping re-raised finding '%s' (%s:%d) — the prior finding '%s' (%s:%d) is still open"
              + " on its own review thread or in the summary, or a maintainer answered it",
          LogSafe.oneLine(finding.title()),
          LogSafe.oneLine(finding.file()),
          finding.line(),
          LogSafe.oneLine(duplicateOf.title()),
          LogSafe.oneLine(duplicateOf.file()),
          duplicateOf.line());
    }
    if (kept.size() == response.findings().size()) {
      return response;
    }
    return ReviewResponse.builder()
        .findings(kept)
        .previousFindingsStatus(response.previousFindingsStatus())
        .summary(FindingVerificationService.recount(response.summary(), kept))
        .build();
  }

  /**
   * The keys of the earlier findings this round's {@code statuses} report resolved: by the key the
   * status carries ({@link #resolvedKeys}), or by its id among those of {@code reportedRound},
   * which is all the security scan's own statuses have.
   */
  private static Set<String> resolvedThisRound(
      List<ReviewResponse.Finding> reportedRound,
      List<ReviewResponse.PreviousFindingStatus> statuses) {
    var keys = resolvedKeys(statuses);
    for (var status : statuses) {
      var id = status.id();
      if (STATUS_RESOLVED.equalsIgnoreCase(status.status())
          && id >= 1
          && id <= reportedRound.size()) {
        var finding = reportedRound.get(id - 1);
        keys.add(SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title()));
      }
    }
    return keys;
  }

  /** What the round over {@code ctx} reads to tell which of the earlier findings it counts. */
  private static BackstopInputs thisRound(
      ReviewContextLoader.ReviewContext ctx,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets,
      BotIdentity botIdentity,
      BiPredicate<ReviewResponse.Finding, Integer> standIns,
      Set<String> modelResolvedKeys) {
    return new BackstopInputs(
        ctx.inlineComments(),
        ConversationComments.of(ctx, botIdentity),
        lineResolver,
        botIdentity,
        ctx.verifiedWriters(),
        renameTargets,
        null,
        Set.of(),
        modelResolvedKeys,
        ctx.inlineCommentsRead().complete() ? standIns : CLOSES_NONE);
  }

  /**
   * Whether {@code raised}, a finding of this round that repeats the open findings {@code
   * repeated}, may be left out (#1890): this round's verdict counts its defect as open, or a
   * maintainer's answers settle it. Only the stored findings that are a defect of {@code raised}
   * say anything of it: {@link DefectIdentity#sameDefect} is not transitive, so one finding can
   * report two defects, replace an item for each or be replaced by a thread for each, and what
   * became of one of them says nothing of the other.
   *
   * <ul>
   *   <li><b>Counted</b>: one of {@code repeated}, or what replaced it through any number of
   *       rounds, that nothing replaced in turn ({@link #withoutReplacedByLaterRounds}) and that
   *       the verdict leaves open ({@link StoredHistory#isCounted}).
   *   <li><b>Settled</b>: raised again under its own file, line and title, the answer to that
   *       finding or to what replaced it is enough. Otherwise each stored finding that is a defect
   *       of {@code raised} needs an answer ({@link StoredHistory#isAnswered}), the closed ones
   *       included: its own, or one to a finding of the same defect that it replaced or that
   *       replaced it.
   * </ul>
   */
  private static boolean isAccountedFor(
      ReviewResponse.Finding raised, List<OpenFinding> repeated, StoredHistory history) {
    if (repeated.isEmpty()) {
      return false;
    }
    // Asked first, since it needs no comparison of the finding with every stored one.
    if (repeated.stream().anyMatch(history::counts)) {
      return true;
    }
    var stored = history.stored();
    BiPredicate<OpenFinding, OpenFinding> replaces = history::replacedBy;
    // Oldest first: one of a round that was not stored stands after every stored round.
    var copies =
        Stream.concat(
                stored.stream()
                    .filter(
                        one ->
                            repeated.contains(one)
                                || DefectIdentity.sameDefect(raised, one.finding())),
                repeated.stream())
            .distinct()
            .toList();
    if (reached(repeated, copies, replaces).stream().anyMatch(history::counts)) {
      return true;
    }
    BiPredicate<OpenFinding, OpenFinding> answers =
        (copy, one) ->
            (copy.equals(one) || DefectIdentity.sameDefect(copy.finding(), one.finding()))
                && history.isAnswered(copy, List.of(raised, one.finding()));
    Predicate<OpenFinding> answeredSince =
        one ->
            reached(List.of(one), copies, replaces).stream()
                .anyMatch(copy -> answers.test(copy, one));
    return copies.stream().filter(one -> sameKey(raised, one.finding())).anyMatch(answeredSince)
        || copies.stream()
            .allMatch(
                one ->
                    answeredSince.test(one)
                        || reached(
                                List.of(one),
                                copies.reversed(),
                                (earlier, copy) -> replaces.test(copy, earlier))
                            .stream()
                            .anyMatch(copy -> answers.test(copy, one)));
  }

  /**
   * What {@link #isAccountedFor} reads, worked out once for all the findings of a round.
   *
   * @param chrono the stored rounds, oldest first
   * @param statuses this round's statuses, screened
   * @param in what the round reads, with the keys of the findings it reports resolved
   * @param stored the findings of the stored rounds, oldest first
   * @param known {@code stored}, to look one up in
   * @param facts the facts of a stored finding
   */
  private record StoredHistory(
      List<ReviewResponse> chrono,
      RoundReplay replay,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      BackstopInputs in,
      List<OpenFinding> stored,
      Set<OpenFinding> known,
      Function<OpenFinding, EntryFacts> facts,
      PostedThreads posted) {

    static StoredHistory of(
        List<ReviewResponse> chrono,
        RoundReplay replay,
        List<ReviewResponse.PreviousFindingStatus> statuses,
        BackstopInputs in) {
      var stored = storedFindings(chrono);
      return new StoredHistory(
          chrono,
          replay,
          statuses,
          in,
          stored,
          new HashSet<>(stored),
          factsIn(chrono, in),
          new PostedThreads(in.inlineComments(), in.botIdentity()));
    }

    /**
     * Whether {@code later}, of a later round, replaced the double-check item {@code copy}, as the
     * verdict reads it: a round that was not stored replaced nothing.
     */
    boolean replacedBy(OpenFinding later, OpenFinding copy) {
      return copy.round() < later.round()
          && isListedOnly(copy.finding())
          && replaces(
              later.finding(), copy.finding(), () -> posted.holds(later.finding(), later.id()))
          && known.contains(later);
    }

    /**
     * Whether this round's verdict counts {@code copy} as open: the stored rounds leave it open,
     * nothing replaced it, and the round does not close it ({@link #isCounted}).
     */
    boolean counts(OpenFinding copy) {
      return isOpen(copy)
          && isCounted(copy)
          && stored.stream().noneMatch(later -> replacedBy(later, copy));
    }

    /** The findings of the stored rounds, oldest first. */
    private static List<OpenFinding> storedFindings(List<ReviewResponse> chrono) {
      var stored = new ArrayList<OpenFinding>();
      for (var r = 0; r < chrono.size(); r++) {
        var findings = chrono.get(r).findings();
        for (var i = 0; i < findings.size(); i++) {
          stored.add(new OpenFinding(findings.get(i), i + 1, r, chrono.size() - 1 - r));
        }
      }
      return stored;
    }

    /** The {@link EntryFacts} of a stored finding, each worked out once. */
    private static Function<OpenFinding, EntryFacts> factsIn(
        List<ReviewResponse> chrono, BackstopInputs in) {
      var shared = sharedAcrossRounds(chrono);
      var directives = maintainerDeclines(in.conversation().all(), in.botIdentity(), in.writers());
      var read = new HashMap<OpenFinding, EntryFacts>();
      return copy ->
          read.computeIfAbsent(
              copy,
              one -> {
                var named = conversationMayName(one.finding(), shared);
                return entryFacts(one, named ? directives : List.of(), named, in);
              });
    }

    /**
     * Whether a maintainer declined {@code copy} or cleared it, and that covers the first of {@code
     * repeats}, the finding raised again, which repeats the second.
     *
     * <p>A decline covers it whatever is pushed later ({@link #isDeclined}), and so does a reply
     * this round's verdict weighs ({@link #isWeighed}); a clear while the code is as it was cleared
     * ({@link #isAsCleared}). A stored {@code justified} that may as well have come from a clear is
     * held to the clear's limit.
     *
     * <p>The finding's own answer covers it at any grade. Another copy's does not cover a finding
     * rated for a thread and more severe than that copy: a maintainer who declined a double-check
     * item has not declined a blocker.
     */
    boolean isAnswered(OpenFinding copy, List<ReviewResponse.Finding> repeats) {
      var finding = copy.finding();
      var raised = Finding.fromAiResponse(repeats.getFirst());
      if (raised.postsInline()
          && !sameKey(repeats.getFirst(), finding)
          && raised.risk().compareTo(Finding.fromAiResponse(finding).risk()) < 0) {
        return false;
      }
      if (isDeclined(copy) || isWeighed(copy)) {
        return true;
      }
      var cleared =
          facts.apply(copy).clearedNote() != null || isRecordedJustified(finding, status -> true);
      return cleared && isAsCleared(copy, repeats);
    }

    /**
     * Whether a maintainer declined {@code copy}: by a directive on the PR conversation, by one on
     * its own thread, or in what a stored round recorded {@code justified}, whatever a later round
     * recorded after it. The record counts under the note the bot gives a declined finding, or
     * while a reply that is no clear stands on the thread: the model reports a cleared thread
     * justified too, and the two are stored alike.
     *
     * <p>A plain reply on the thread is a decline only once a round recorded it. Until then nothing
     * says whether it declined the finding or promised a fix, so it settles nothing once the thread
     * is closed ({@link #isWeighed} for an open one). A round records it only for a finding of the
     * newest round that raised any: the backstop weighs an older one's reply anew each round and
     * stores nothing.
     */
    private boolean isDeclined(OpenFinding copy) {
      var finding = copy.finding();
      var read = facts.apply(copy);
      var declinedNote = conversationDeclinedNote(in.botIdentity());
      return !read.declines().isEmpty()
          || declinedOnOwnThread(copy)
          || isRecordedJustified(finding, status -> declinedNote.equals(status.note()))
          || (read.answeredRoot() != null
              && !read.mayBeCleared()
              && isRecordedJustified(finding, status -> true));
    }

    /**
     * Whether a maintainer declined {@code open} with a decline directive replied on its own
     * thread, located as {@link #clearedOnOwnThread} locates it. A directive whose own lines
     * ({@link #conversationDeclines}) name another finding is about that one; what the reason below
     * them cites names nothing.
     */
    private boolean declinedOnOwnThread(OpenFinding open) {
      var finding = open.finding();
      var root = markerRootComment(finding, open.id(), in.inlineComments(), in.botIdentity());
      if (root == null) {
        return false;
      }
      var lines = ownThreadLines(finding, root, in.inlineComments());
      return humanReplies(root, in.inlineComments(), in.botIdentity(), in.writers()).stream()
          .flatMap(body -> conversationDeclines(body, in.botIdentity()).stream())
          .anyMatch(
              decline -> threadDirectiveNamesItsFinding(decline.naming(), finding.file(), lines));
    }

    /**
     * Whether this round's verdict weighs the reply a maintainer wrote on {@code copy}'s thread, as
     * the backstop does for a finding that is still open and there ({@link #threadReplyEntry}).
     */
    private boolean isWeighed(OpenFinding copy) {
      var read = facts.apply(copy);
      return read.answeredRoot() != null
          && !read.mayBeCleared()
          && !read.modelResolved()
          && read.present()
          && isOpen(copy);
    }

    /** Whether the stored rounds leave {@code copy} open, and no later copy under its key. */
    private boolean isOpen(OpenFinding copy) {
      return copy.equals(replay.open().get(findingKey(copy.finding())));
    }

    /**
     * Whether a stored round recorded this copy {@code justified} in a status {@code which} takes.
     */
    private boolean isRecordedJustified(
        ReviewResponse.Finding copy, Predicate<ReviewResponse.PreviousFindingStatus> which) {
      return justifiedPriorFindings(chrono.reversed(), which).stream().anyMatch(one -> one == copy);
    }

    /**
     * Whether a maintainer's clear of {@code cleared} still covers the code: its file, those of
     * {@code repeats} (the finding raised again and the one it repeats, which can be on two more
     * files) and every changed file the cleared one's text names are as they were in the round that
     * raised the cleared one. The same limit as for a finding cleared from the conversation ({@link
     * #withoutConversationCleared}): a change can bring the defect back.
     */
    private boolean isAsCleared(OpenFinding cleared, List<ReviewResponse.Finding> repeats) {
      var round = cleared.priorRound();
      return unchangedSince(round, cleared.finding(), in.lineResolver())
          && repeats.stream().allMatch(one -> unchangedSince(round, one, in.lineResolver()))
          && !NamedFiles.changedSince(round, cleared.finding(), in.lineResolver());
    }

    /**
     * Whether this round has a status for {@code copy}, one of the round it reports on, other than
     * {@code justified}. One reported resolved is asked about before ({@link
     * EntryFacts#modelResolved}), so this is the verdict's {@code unresolved}.
     */
    private boolean isKeptOpen(OpenFinding copy) {
      var reported = replay.reportedRound();
      var key = findingKey(copy.finding());
      return statuses.stream()
          .filter(status -> !STATUS_JUSTIFIED.equalsIgnoreCase(status.status()))
          .map(ReviewResponse.PreviousFindingStatus::id)
          .anyMatch(
              id ->
                  id >= 1
                      && id <= reported.size()
                      && Objects.equals(key, findingKey(reported.get(id - 1))));
    }

    /**
     * Whether this round's verdict counts {@code open} as open, in the order {@link #backstopEntry}
     * reads it. One cleared, declined on the PR conversation, reported resolved or gone from the
     * diff is not counted, whatever a re-check of the decline then says. One the round keeps open
     * by its status ({@link #isKeptOpen}) is, in spite of a reply on its thread or a landed fix,
     * which only the backstop reads; the stand-in rule still closes it ({@link
     * #closeStandInSecrets}).
     */
    private boolean isCounted(OpenFinding open) {
      var read = facts.apply(open);
      if (read.clearedNote() != null
          || !read.declines().isEmpty()
          || read.modelResolved()
          || !read.present()) {
        return false;
      }
      return (isKeptOpen(open) || (read.answeredRoot() == null && !fixLanded(open, in)))
          && !closesAsStandIn(open, read, in);
    }
  }

  /**
   * {@code from} and what {@code joins} reaches from it among {@code copies}, taken in their order:
   * given a finding and one reached already, it says whether the first is reached from the second.
   */
  private static List<OpenFinding> reached(
      List<OpenFinding> from,
      List<OpenFinding> copies,
      BiPredicate<OpenFinding, OpenFinding> joins) {
    var reached = new ArrayList<OpenFinding>();
    for (var copy : copies) {
      if (from.contains(copy) || reached.stream().anyMatch(one -> joins.test(copy, one))) {
        reached.add(copy);
      }
    }
    return reached;
  }

  /**
   * Where a finding's review thread is looked for when a rule depends on the thread existing rather
   * than on the finding being rated for one. A finding of a stored round has a thread when the pull
   * request carries the bot's root comment for it ({@link #rootCommentId}): a thread GitHub
   * refused, one past the comment cap and one never published are not there. A finding of the round
   * being built has none yet, so {@code announced} says whether the round is set to post one.
   *
   * <p>Built once per verdict: the keys of the bot's marked root comments are read here, so asking
   * about a finding is a lookup. Only a pull request that still carries comments from before keys
   * existed is scanned per finding.
   */
  public static final class Threads {

    private final PostedThreads posted;
    private final Predicate<ReviewResponse.Finding> announced;
    private final Map<Integer, Map<ReviewResponse.Finding, Optional<ReviewResponse.Finding>>>
        laterReplacements = new HashMap<>();
    private List<ReviewResponse> laterReplacementsOf;

    /**
     * @param inlineComments the pull request's review comments, or {@code null} when none were
     *     read, in which case no stored finding counts as threaded
     * @param announced whether a finding of the round being built is set to get a thread
     */
    public Threads(
        List<GitHubReviewClient.PullRequestComment> inlineComments,
        BotIdentity botIdentity,
        Predicate<ReviewResponse.Finding> announced) {
      this.posted = new PostedThreads(inlineComments, botIdentity);
      this.announced = announced;
    }

    /** Whether a finding of the round being built is set to get a thread. */
    boolean announced(ReviewResponse.Finding finding) {
      return announced.test(finding);
    }

    /**
     * Whether the stored {@code finding}, at the 1-based {@code position} of its round, has one.
     */
    boolean posted(ReviewResponse.Finding finding, int position) {
      return posted.holds(finding, position);
    }

    /**
     * {@link FollowUpAnalyzer#laterReplacement} of {@code prior} at {@code round}, worked out once
     * per list of stored rounds: the verdict asks it of every double-check item twice, for the
     * items replaced and for those replaced now. The answer is kept per round, since the search
     * starts after the round asked about and one finding object can sit in two rounds.
     */
    private Optional<ReviewResponse.Finding> laterReplacement(
        List<ReviewResponse> priorAiResponses,
        List<ReviewResponse> chrono,
        int round,
        ReviewResponse.Finding prior) {
      if (laterReplacementsOf != priorAiResponses) {
        laterReplacements.clear();
        laterReplacementsOf = priorAiResponses;
      }
      return laterReplacements
          .computeIfAbsent(round, r -> new IdentityHashMap<>())
          .computeIfAbsent(
              prior, item -> FollowUpAnalyzer.laterReplacement(chrono, round, item, posted::holds));
    }
  }

  /** The bot's threads on the pull request, with the keys their markers carry read once. */
  static final class PostedThreads {

    private final List<GitHubReviewClient.PullRequestComment> inlineComments;
    private final BotIdentity botIdentity;
    private final Set<String> keys = new HashSet<>();
    private final boolean everyRootIsKeyed;

    PostedThreads(
        List<GitHubReviewClient.PullRequestComment> inlineComments, BotIdentity botIdentity) {
      this.inlineComments = inlineComments;
      this.botIdentity = botIdentity;
      var unkeyed = false;
      if (inlineComments != null) {
        for (var comment : botRootComments(inlineComments, botIdentity).toList()) {
          var key = SuggestionFormatter.parseFindingKey(comment.body());
          key.ifPresent(keys::add);
          unkeyed |= key.isEmpty();
        }
      }
      this.everyRootIsKeyed = !unkeyed;
    }

    /**
     * Whether the pull request carries the bot's thread for a stored finding at {@code position}.
     */
    boolean holds(ReviewResponse.Finding finding, int position) {
      if (inlineComments == null) {
        return false;
      }
      if (keys.contains(
          SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title()))) {
        return true;
      }
      return !everyRootIsKeyed
          && rootCommentId(finding, position, inlineComments, botIdentity) != null;
    }
  }

  /**
   * The prior "Things to double-check" items ({@link #isListedOnly}) that a later finding replaced
   * (#951), by identity: each such item a round raised that a finding of a later round, or of
   * {@code current}, {@link #replaces replaces}.
   *
   * <p>An item listed only under "Things to double-check" can get a thread only by being raised
   * again, and a later round that raises it inline — the verifier now confident enough to post it,
   * or the model rating it higher — promotes it. The two are one defect: the later copy is the one
   * the pull request shows on the diff, and it is the one counted, so the earlier copy leaves the
   * open set. Before this, both were listed and counted, and the summary cross-referenced the
   * double-check copy to the inline one it duplicated. A later copy that is listed too replaces it
   * the same way, so a restatement a round raised before the guard dropped such duplicates ({@link
   * #withoutOpenThreadDuplicates}) is counted once from then on.
   *
   * <p>A finding that posted inline is never replaced: its thread stays open until something closes
   * it, and the guard keeps a restatement of it from being posted at all.
   *
   * @param priorAiResponses every completed prior round's parsed response, newest first
   * @param current this round's findings
   * @param threads where a replacing finding's thread is looked for
   */
  public static Set<ReviewResponse.Finding> replacedPriors(
      List<ReviewResponse> priorAiResponses,
      List<ReviewResponse.Finding> current,
      Threads threads) {
    Set<ReviewResponse.Finding> replaced = Collections.newSetFromMap(new IdentityHashMap<>());
    if (priorAiResponses == null) {
      return replaced;
    }
    var chrono = toChronological(priorAiResponses);
    for (var r = 0; r < chrono.size(); r++) {
      if (chrono.get(r) == null) {
        continue;
      }
      for (var prior : raisedIn(chrono.get(r))) {
        if (isListedOnly(prior)
            && (threads.laterReplacement(priorAiResponses, chrono, r, prior).isPresent()
                || currentReplacement(current, prior, threads).isPresent())) {
          replaced.add(prior);
        }
      }
    }
    return replaced;
  }

  /**
   * The stored findings that are listed as an earlier copy of themselves, each mapped to that copy.
   * A finding raised again under its own file, line and title is one stored finding to every
   * replay, since both copies carry one key, and the later copy is the one a replay keeps. While
   * nothing closed the finding in between, the earlier copy is the one listed when:
   *
   * <ul>
   *   <li>it blocks under some {@link BlockingStrictness} and the later copy does not. A re-raise
   *       at a lower grade never takes an open blocker out of the verdict: a HIGH at high
   *       confidence raised again as MEDIUM, then as LOW, went from changes requested to a comment
   *       with nothing resolved, declined or changed. The grade that blocks is carried across any
   *       number of re-raises, and the ways to close the finding stay the only ways to clear it;
   *   <li>it is a double-check item, the later copy is rated for a thread and lower, and that
   *       thread is not on the pull request (refused, or past the comment cap). With the thread
   *       posted the thread carries the item; without it the defect would read at the copy's lower
   *       rating with no thread, so it is the item it was, at its own grade.
   * </ul>
   *
   * <p>Otherwise the later copy is listed, a re-raise at a higher grade included.
   *
   * @param priorAiResponses every completed prior round's parsed response, newest first
   */
  public static Map<ReviewResponse.Finding, ReviewResponse.Finding> listedAsEarlierCopy(
      List<ReviewResponse> priorAiResponses, Threads threads) {
    Map<ReviewResponse.Finding, ReviewResponse.Finding> listedAs = new IdentityHashMap<>();
    if (priorAiResponses == null) {
      return listedAs;
    }
    var chrono = toChronological(priorAiResponses).stream().filter(Objects::nonNull).toList();
    var listed = new HashMap<String, ReviewResponse.Finding>();
    for (var r = 0; r < chrono.size(); r++) {
      var findings = chrono.get(r).findings();
      for (var i = 0; i < findings.size(); i++) {
        var copy = findings.get(i);
        var position = i + 1;
        var key = findingKey(copy);
        var earlier = listed.get(key);
        var kept =
            earlier != null
                    && outranks(earlier, copy, () -> threads.posted(copy, position))
                    && isOpenBefore(chrono, r, key)
                ? earlier
                : copy;
        if (kept != copy) {
          listedAs.put(copy, kept);
        }
        listed.put(key, kept);
      }
    }
    return listedAs;
  }

  /** Whether {@code earlier} is listed in place of {@code copy}, the same finding raised again. */
  private static boolean outranks(
      ReviewResponse.Finding earlier, ReviewResponse.Finding copy, BooleanSupplier copyHasThread) {
    var before = Finding.fromAiResponse(earlier);
    var after = Finding.fromAiResponse(copy);
    if (Arrays.stream(BlockingStrictness.values())
        .anyMatch(mode -> mode.isBlocking(before) && !mode.isBlocking(after))) {
      return true;
    }
    // The later copy is rated for a thread here: one that is only listed, at no higher rating, is
    // dropped as a restatement of the item before it is stored (restatesListed).
    return !before.postsInline()
        && before.risk().compareTo(after.risk()) < 0
        && !copyHasThread.getAsBoolean();
  }

  /**
   * Whether the finding under {@code key} is still open when round {@code round} adds its own
   * findings: open after the rounds before it, and not closed by that round itself. A round closes
   * before it raises ({@link #replayRounds}): its statuses and the earlier rounds' closes it
   * recorded take a finding out, and a copy it raises under the same key is a new finding. Read
   * without the round's own closes, a blocker the round resolved and raised again lower came back
   * at its old grade a round later, and nothing could clear it.
   */
  private static boolean isOpenBefore(List<ReviewResponse> chrono, int round, String key) {
    var replay = replayRounds(chrono.subList(0, round));
    closeAddressed(
        replay.open(), replay.reportedRound(), chrono.get(round).previousFindingsStatus());
    closeEarlierRound(replay.open(), chrono.get(round).closedEarlierRound());
    return replay.open().containsKey(key);
  }

  /**
   * Whether a finding is published only as a "Things to double-check" item, with no review thread
   * ({@link Finding#postsInline} false).
   */
  private static boolean isListedOnly(ReviewResponse.Finding finding) {
    return !Finding.fromAiResponse(finding).postsInline();
  }

  /**
   * Whether {@code prior} is a double-check item a finding of {@code later} replaced: what takes an
   * item out of the open set of every round after them ({@link #withoutReplacedByLaterRounds}).
   *
   * @param later the stored rounds after the one that opened {@code prior}, newest first
   * @param posted the bot's threads, read once for every item asked about
   */
  static boolean isReplacedIn(
      List<ReviewResponse> later, ReviewResponse.Finding prior, PostedThreads posted) {
    return isListedOnly(prior)
        && laterReplacement(toChronological(later), -1, prior, posted::holds).isPresent();
  }

  /** The first finding of a stored round after {@code round} that replaces {@code prior}. */
  private static Optional<ReviewResponse.Finding> laterReplacement(
      List<ReviewResponse> chrono,
      int round,
      ReviewResponse.Finding prior,
      BiPredicate<ReviewResponse.Finding, Integer> posted) {
    for (var r = round + 1; r < chrono.size(); r++) {
      var later =
          chrono.get(r) == null ? List.<ReviewResponse.Finding>of() : chrono.get(r).findings();
      for (var i = 0; i < later.size(); i++) {
        var finding = later.get(i);
        var position = i + 1;
        if (replaces(finding, prior, () -> posted.test(finding, position))) {
          return Optional.of(later.get(i));
        }
      }
    }
    return Optional.empty();
  }

  /** The first of the findings of the round being built that replaces {@code prior}. */
  private static Optional<ReviewResponse.Finding> currentReplacement(
      List<ReviewResponse.Finding> current, ReviewResponse.Finding prior, Threads threads) {
    return current.stream()
        .filter(finding -> replaces(finding, prior, () -> threads.announced(finding)))
        .findFirst();
  }

  /**
   * Whether {@code finding} replaces {@code prior}, an earlier double-check item (#951): it is the
   * same defect ({@link DefectIdentity#sameDefect}), and it either has a review thread ({@code
   * threaded}) or is rated no lower. A finding with a thread is the thread the item never had,
   * whatever the two ratings: kept beside it, the item was listed under "Same issue as" its own
   * thread and the defect counted twice (ThrillhouseBot-test#303, {@code zig/Dockerfile:2}). An
   * item is rated medium at most ({@link FindingPlacement}), so the rating it gives up cannot hold
   * a verdict. The thread must exist ({@link Threads}): a lower-rated copy whose thread never
   * reached the pull request leaves the item listed at its own rating. A less severe restatement
   * with no thread does not replace it either: the prior says more, and the guard drops a listed
   * one ({@link #restatesListed}).
   *
   * <p>A thread also replaces the item it restates some lines away when one of the two cites the
   * lines of the other ({@link DefectIdentity#restatesCitedLines}, #1630). Only a thread does, and
   * no other pass asks that, since a wrong answer there would drop a finding nobody has seen. Here
   * it takes an item that was listed out of the counts, so once the thread closes the review can
   * approve with the item's defect unfixed.
   *
   * <p>Not {@link #isSameFinding}: its content-overlap arm has no line bound and reads two rows of
   * one config table as one defect, so a finding about one key replaced the still-open item about
   * the next (#961). Replacement removes the prior from the counts even when the model reports it
   * {@code unresolved} this round, so it takes the anchored identity alone.
   */
  static boolean replaces(
      ReviewResponse.Finding finding, ReviewResponse.Finding prior, BooleanSupplier threaded) {
    return replaces(Finding.fromAiResponse(finding), Finding.fromAiResponse(prior), threaded);
  }

  /** {@link #replaces(ReviewResponse.Finding, ReviewResponse.Finding, BooleanSupplier)}. */
  static boolean replaces(Finding finding, Finding prior, boolean threaded) {
    return replaces(finding, prior, () -> threaded);
  }

  private static boolean replaces(Finding finding, Finding prior, BooleanSupplier threaded) {
    // The identity tests first: the thread is looked up only for the few pairs that pass one.
    if (DefectIdentity.sameDefect(finding, prior)) {
      return finding.risk().compareTo(prior.risk()) <= 0 || threaded.getAsBoolean();
    }
    return DefectIdentity.restatesCitedLines(finding, prior) && threaded.getAsBoolean();
  }

  /**
   * Whether {@code finding}, a new double-check item, restates {@code prior}, an open one, at no
   * higher severity, so listing it again would count one defect twice (#951). Identity is the one
   * replacement uses ({@link DefectIdentity#sameDefect}, #961): an item about a different key on a
   * nearby row is a new item, not a second copy.
   */
  private static boolean restatesListed(
      ReviewResponse.Finding finding, ReviewResponse.Finding prior) {
    return DefectIdentity.sameDefect(finding, prior)
        && Finding.fromAiResponse(finding).risk().compareTo(Finding.fromAiResponse(prior).risk())
            >= 0;
  }

  /**
   * {@code statuses} without the {@code unresolved} entries naming a finding in {@code replaced}
   * (#951): the finding that replaced it is counted in its place, so counting both listed one
   * defect twice. Every other entry is kept, in order.
   *
   * @param previous the effective previous round's findings, the id space of {@code statuses}
   */
  public static List<ReviewResponse.PreviousFindingStatus> withoutReplaced(
      List<ReviewResponse.Finding> previous,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      Set<ReviewResponse.Finding> replaced) {
    return withoutReplaced(previous, statuses, replaced, Map.of());
  }

  /**
   * As {@link #withoutReplaced(List, List, Set)}, except that an item this round's own finding
   * replaced ({@code replacedNow}, {@link #replacedThisRound}) keeps an {@code unresolved} status
   * under {@link #REPLACED_NOTE} (#969): it was carried into this round, so the status table counts
   * it as still present, carried by its replacement, and its buckets add up to the findings carried
   * in. {@link #stillOpenFindings} lists the replacement in its place, once.
   */
  public static List<ReviewResponse.PreviousFindingStatus> withoutReplaced(
      List<ReviewResponse.Finding> previous,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      Set<ReviewResponse.Finding> replaced,
      Map<ReviewResponse.Finding, ReviewResponse.Finding> replacedNow) {
    if (replaced.isEmpty()) {
      return statuses;
    }
    var kept = new ArrayList<ReviewResponse.PreviousFindingStatus>(statuses.size());
    for (var status : statuses) {
      var id = status.id();
      var finding =
          STATUS_UNRESOLVED.equalsIgnoreCase(status.status()) && id >= 1 && id <= previous.size()
              ? previous.get(id - 1)
              : null;
      if (finding == null || !replaced.contains(finding)) {
        kept.add(status);
      } else if (replacedNow.containsKey(finding)) {
        logPromotion(replacedNow.get(finding), finding);
        kept.add(new ReviewResponse.PreviousFindingStatus(id, STATUS_UNRESOLVED, REPLACED_NOTE));
      }
    }
    return kept;
  }

  /**
   * A backstop entry once replacement is applied (#951, #969): the entry as it is when its finding
   * was not replaced; its hold under {@link #REPLACED_NOTE} when this round's own finding replaced
   * it, so the status table still counts it; its close as it is when the round closed it and raised
   * the defect again, so the finding carried in still leaves with a status (#1437), as the
   * effective round's does ({@link #withoutReplaced}); {@code null} when an earlier round's finding
   * replaced it, since the replacing finding counts it.
   */
  public static HeldPrevious carriedByReplacement(
      HeldPrevious hold,
      Set<ReviewResponse.Finding> replaced,
      Map<ReviewResponse.Finding, ReviewResponse.Finding> replacedNow) {
    if (!replaced.contains(hold.finding())) {
      return hold;
    }
    if (!replacedNow.containsKey(hold.finding())) {
      return null;
    }
    if (!hold.holdsOpen()) {
      return hold;
    }
    logPromotion(replacedNow.get(hold.finding()), hold.finding());
    return new HeldPrevious(hold.status().withNote(REPLACED_NOTE), hold.finding());
  }

  /**
   * Note on the status of a double-check item this round raised again as a new finding (#969). The
   * item stays open, as that finding, so it is still present; it is counted once, listed once.
   */
  static final String REPLACED_NOTE =
      "Raised again in this round as a new finding, which carries it; counted once, as that"
          + " finding.";

  /**
   * The prior double-check items a finding of {@code current} replaces this round (#969), each
   * mapped to the finding replacing it, by identity: the items {@link #replacedPriors} names that
   * no later earlier round's finding had replaced already. Such an item was still open coming into
   * this round, so its replacement is the same defect open since an earlier review, not a new one.
   * An item an earlier round replaced was carried by that round's finding instead.
   *
   * @param priorAiResponses every completed prior round's parsed response, newest first
   * @param threads where a replacing finding's thread is looked for
   */
  public static Map<ReviewResponse.Finding, ReviewResponse.Finding> replacedThisRound(
      List<ReviewResponse> priorAiResponses,
      List<ReviewResponse.Finding> current,
      Threads threads) {
    Map<ReviewResponse.Finding, ReviewResponse.Finding> replaced = new IdentityHashMap<>();
    if (priorAiResponses == null) {
      return replaced;
    }
    var chrono = toChronological(priorAiResponses);
    for (var r = 0; r < chrono.size(); r++) {
      if (chrono.get(r) == null) {
        continue;
      }
      for (var prior : raisedIn(chrono.get(r))) {
        if (isListedOnly(prior)
            && threads.laterReplacement(priorAiResponses, chrono, r, prior).isEmpty()) {
          currentReplacement(current, prior, threads)
              .ifPresent(finding -> replaced.put(prior, finding));
        }
      }
    }
    return replaced;
  }

  /**
   * Logs that this round's {@code finding} carries {@code prior}, an open double-check item it
   * replaced, so a round that posts a thread for it and counts it as still open rather than new
   * says which match did it (#1319: two threads posted on ThrillhouseBot-test#295 and #296, one new
   * finding counted).
   */
  private static void logPromotion(ReviewResponse.Finding finding, ReviewResponse.Finding prior) {
    Log.infof(
        "Counting '%s' (%s:%d) as the earlier double-check item '%s' (%s:%d) it replaces: still"
            + " open since an earlier review, not new",
        LogSafe.oneLine(finding.title()),
        LogSafe.oneLine(finding.file()),
        finding.line(),
        LogSafe.oneLine(prior.title()),
        LogSafe.oneLine(prior.file()),
        prior.line());
  }

  /**
   * Removes from the backstop's open set every double-check item a later earlier round's finding
   * replaced (#951), logging both. The later copy is the one the pull request shows and the one
   * counted; the replaced copy leaves the open set (#1319): a replaced copy is not counted, so left
   * in and held it took the defect out of the counts (ThrillhouseBot-test #303's total fell from 21
   * to 19 with nothing resolved). An item this round's own finding replaces stays: it is held and
   * carried by that finding ({@link #carriedByReplacement}).
   */
  private static void withoutReplacedByLaterRounds(
      Map<String, OpenFinding> open,
      List<ReviewResponse> chrono,
      BiPredicate<ReviewResponse.Finding, Integer> posted) {
    open.values()
        .removeIf(
            member -> {
              var prior = member.finding();
              var replacement =
                  isListedOnly(prior)
                      ? laterReplacement(chrono, member.round(), prior, posted)
                      : Optional.<ReviewResponse.Finding>empty();
              replacement.ifPresent(finding -> logCountedOnce(prior, finding));
              return replacement.isPresent();
            });
  }

  /** Logs that {@code merged} is counted once, as {@code kept}, the finding it was matched to. */
  private static void logCountedOnce(ReviewResponse.Finding merged, ReviewResponse.Finding kept) {
    Log.infof(
        "Counting '%s' (%s:%d) once, as '%s' (%s:%d): the same defect raised in another round",
        LogSafe.oneLine(merged.title()),
        LogSafe.oneLine(merged.file()),
        merged.line(),
        LogSafe.oneLine(kept.title()),
        LogSafe.oneLine(kept.file()),
        kept.line());
  }

  /**
   * One entry per open finding the round's own statuses do not already count: an {@code unresolved}
   * hold, or the status that accounts for a finding the backstop no longer holds (#957).
   *
   * <p>An open finding is the unit that is listed, counted and closed. Whether two findings are one
   * defect is decided once, when the later one is raised: the guard drops a repeat of an open
   * thread ({@link #withoutOpenThreadDuplicates}, by {@link #isRepeat}) and a thread replaces the
   * double-check item it was raised for ({@link #replacedPriors}, by {@link #replaces}), and the
   * stored rounds carry that decision. Nothing is merged here afterwards. The backstop used to
   * group the open findings of different rounds that read alike by the looser {@link
   * #isSameFinding} and keep one entry per group, which made the open set depend on things that
   * change from round to round with nothing resolved:
   *
   * <ul>
   *   <li>the member kept was the most severe, the earliest among equals, so an open thread left
   *       the list for a double-check item or for another thread (ThrillhouseBot-test#292, #303);
   *   <li>a finding the round's model reported on was not in a group at all, so the same two
   *       findings were two entries while the newer was reported and one once it was not, and the
   *       total fell a round or two after the newer was raised;
   *   <li>a reply or a {@code resolved} on one member's thread settled every member, including a
   *       more severe one with no thread.
   * </ul>
   *
   * <p>Two findings the strict test would pair and that were both stored, a restatement more severe
   * than the open thread it restates, are two entries in every round: listing a defect twice is the
   * safe direction, and an entry that leaves with no status is not.
   *
   * @param shared the posted locators two findings of the stored rounds share ({@link
   *     #sharedAcrossRounds}), which no conversation directive names
   */
  private List<HeldPrevious> heldEntries(
      Collection<OpenFinding> open, Set<String> shared, BackstopInputs in) {
    var held = new ArrayList<HeldPrevious>();
    var directives = maintainerDeclines(in.conversation().all(), in.botIdentity(), in.writers());
    var code = in.reviewedCode() == null ? null : ReviewContextLoader.memoize(in.reviewedCode());
    for (var member : open) {
      var named = conversationMayName(member.finding(), shared);
      var entry =
          backstopEntry(
              member, entryFacts(member, named ? directives : List.of(), named, in), in, code);
      if (entry != null) {
        held.add(entry);
      }
    }
    return held;
  }

  /**
   * The backstop's entry for one open finding. Every open finding gets one, so the summary's counts
   * add up to the findings carried in (#957); a finding that left the open set with no status was
   * in no bucket at all. In order:
   *
   * <ol>
   *   <li>its code is no longer in the diff and the round's own status already reported it
   *       superseded: no entry ({@code null});
   *   <li>a maintainer cleared it, from the PR conversation ({@link #clearedInConversation}) or
   *       with a directive replied on its own thread ({@link #clearedOnOwnThread}): {@code
   *       resolved}, as {@link #clearNamedInConversation} records it, whether or not its code is
   *       still in the diff, so the clear is not swallowed by the supersede below and the cleared
   *       thread still gets its reply (#1066);
   *   <li>this round's model reported it {@code resolved} under its key (#1319): {@code resolved};
   *   <li>its code is no longer in the diff: {@code superseded}, as the effective previous round's
   *       finding whose code left the diff is, or {@code resolved} when its suggested replacement
   *       is in the file;
   *   <li>a maintainer declined it from the PR conversation: re-checked as {@link
   *       #declineNamedInConversation} re-checks it — {@code justified}, or held when a lone
   *       decline's premise is contradicted by the reviewed code;
   *   <li>its thread carries no maintainer reply: {@code resolved} when its suggested fix is now in
   *       the diff ({@link #suggestedFixLanded}, #1066), {@code resolved} under {@link
   *       SecurityScan#STAND_IN_NOTE} when it reports a secret on lines that assign only an
   *       interpolation or a placeholder (the stand-in test {@code in} carries, #1631) and no one
   *       who may be a maintainer answered it, else an {@code unresolved} hold;
   *   <li>else the outcome of that reply ({@link #heldPreviousFindings(List, List, ReplyThreads,
   *       List, DiffLineResolver, Map, Supplier)}).
   * </ol>
   *
   * <p>The conversation directives are the only hatches a finding with no thread has (#548, #709).
   * The reply is located by the round-relative marker ({@link OpenFinding#id()}) plus the finding's
   * own content rather than by title, so a null-title finding's thread is still seen and a
   * thread-less finding cannot bind to a different finding that reused the same marker index in
   * another round.
   *
   * <p>Every status but a hold carries {@link #EARLIER_ROUND_ID}, and every status carries the
   * finding itself ({@link ReviewResult.EarlierRound}), which is how the consumers that would read
   * a round-relative id tell it apart (#959). A {@code resolved} or {@code superseded} entry also
   * carries the root of the finding's own thread ({@link #markerRootComment}), so the thread is
   * resolved, and the round records the close ({@link ReviewResponse#closedEarlierRound}), so a
   * later round's replay no longer carries the finding and neither resolves nor names it again
   * (#1066, #470). A hold and a standing decline are recomputed every round.
   *
   * <p>Presence is resolved through {@code renameTargets} the same way {@link #hasVanished} does:
   * the finding's flagged code lives at its rename target, not its pre-rename path, when the file
   * was renamed-and-edited (F5).
   */
  private HeldPrevious backstopEntry(
      OpenFinding member, EntryFacts facts, BackstopInputs in, Supplier<String> code) {
    if (!facts.present() && in.supersededThisRound().contains(findingKey(member.finding()))) {
      return null;
    }
    if (facts.clearedNote() != null) {
      return closed(member, STATUS_RESOLVED, facts.clearedNote(), in);
    }
    if (facts.modelResolved()) {
      return closed(member, STATUS_RESOLVED, MODEL_RESOLVED_NOTE, in);
    }
    if (!facts.present()) {
      return vanishedEntry(member, in);
    }
    if (!facts.declines().isEmpty()) {
      return conversationDeclineEntry(member, facts, in, code);
    }
    if (facts.answeredRoot() == null) {
      return unansweredEntry(member, facts, in);
    }
    return threadReplyEntry(member, facts, in, code);
  }

  /**
   * {@link #backstopEntry}'s entry for a present finding no maintainer answered: {@code resolved}
   * when its suggested fix is in the diff, or when it reports a secret on lines that assign only an
   * interpolation or a placeholder and no one who may be a maintainer answered it either ({@link
   * #answeredByAMaintainer}, #1631), else an {@code unresolved} hold.
   */
  private static HeldPrevious unansweredEntry(
      OpenFinding member, EntryFacts facts, BackstopInputs in) {
    if (fixLanded(member, in)) {
      return closed(member, STATUS_RESOLVED, FIX_LANDED_NOTE, in);
    }
    if (closesAsStandIn(member, facts, in)) {
      logStandInClose(member.finding());
      return closed(member, STATUS_RESOLVED, SecurityScan.STAND_IN_NOTE, in);
    }
    return hold(member, HELD_NOTE);
  }

  /** {@link #suggestedFixLanded} for an open finding no maintainer answered. */
  private static boolean fixLanded(OpenFinding member, BackstopInputs in) {
    return suggestedFixLanded(member.finding(), in.lineResolver(), in.renameTargets());
  }

  /** Whether the stand-in rule closes an open finding no maintainer answered (#1631). */
  private static boolean closesAsStandIn(OpenFinding member, EntryFacts facts, BackstopInputs in) {
    var finding = member.finding();
    return in.standIns().test(finding, member.priorRound())
        && !answeredByAMaintainer(
            finding,
            member.id(),
            in.inlineComments(),
            in.conversation(),
            in.botIdentity(),
            facts.conversationNames());
  }

  /** Logs the close of a carried finding the stand-in rule closes (#1631). */
  private static void logStandInClose(ReviewResponse.Finding finding) {
    Log.infof(
        "Closing '%s' (%s:%d), open since an earlier review: the lines it reports on assign only an"
            + " interpolation or a placeholder",
        LogSafe.oneLine(finding.title()), LogSafe.oneLine(finding.file()), finding.line());
  }

  /**
   * {@link #backstopEntry}'s entry for a finding whose code is no longer there: {@code resolved}
   * when its suggested replacement is in the file ({@link #replacementLanded}), else {@code
   * superseded}.
   */
  private static HeldPrevious vanishedEntry(OpenFinding member, BackstopInputs in) {
    return replacementLanded(member.finding(), in.lineResolver(), in.renameTargets())
        ? closed(member, STATUS_RESOLVED, REPLACEMENT_LANDED_NOTE, in)
        : closed(member, STATUS_SUPERSEDED, SUPERSEDED_NOTE, in);
  }

  /**
   * {@link #backstopEntry}'s entry for a present finding a maintainer declined from the PR
   * conversation: re-checked as {@link #declineNamedInConversation} re-checks it.
   */
  private HeldPrevious conversationDeclineEntry(
      OpenFinding target, EntryFacts facts, BackstopInputs in, Supplier<String> code) {
    var reviewed = declineRecheckEnabled && code != null ? code.get() : null;
    var status =
        conversationDeclineStatus(
            target.id(),
            target.finding(),
            facts.declines().stream().map(ConversationDecline::reason).toList(),
            reviewed,
            in.botIdentity());
    return STATUS_UNRESOLVED.equals(status.status())
        ? hold(target, status.note())
        : settled(
            target,
            STATUS_JUSTIFIED,
            status.note(),
            markerRootComment(
                target.finding(), target.id(), in.inlineComments(), in.botIdentity()));
  }

  /**
   * {@link #backstopEntry}'s entry for a present finding a maintainer answered on its thread: held
   * when a lone decline does not hold up ({@link #reopenedEarlierDecline}), else a standing decline
   * on that thread.
   */
  private HeldPrevious threadReplyEntry(
      OpenFinding target, EntryFacts facts, BackstopInputs in, Supplier<String> code) {
    var reopened = reopenedEarlierDecline(target, facts.answeredRoot(), in, code);
    return reopened != null
        ? hold(target, reopened)
        : settled(
            target,
            STATUS_JUSTIFIED,
            STANDING_DECLINE_NOTE,
            ownThreadRoot(target, facts.answeredRoot(), in));
  }

  /**
   * What {@link #backstopEntry} decides on for one open finding: whether it is still there ({@link
   * #isStillOpen}), the root of its own thread when a maintainer answered there, the note a
   * maintainer's clear closes it under, whether one cleared it or nothing tells that a clear naming
   * it is older ({@link ConversationComments.Since#maybeAfter}), which closes nothing and is no
   * decline either, the conversation directives declining it, whether this round's model reported
   * it {@code resolved} under its key, and whether a conversation directive may name it ({@link
   * #conversationMayName}).
   */
  private record EntryFacts(
      boolean present,
      Long answeredRoot,
      String clearedNote,
      boolean mayBeCleared,
      List<ConversationDecline> declines,
      boolean modelResolved,
      boolean conversationNames) {}

  /**
   * @param conversationNames whether a conversation directive may name the finding ({@link
   *     #conversationMayName}); when it may not, only its own thread can clear it
   */
  private static EntryFacts entryFacts(
      OpenFinding member,
      List<ConversationDecline> directives,
      boolean conversationNames,
      BackstopInputs in) {
    var finding = member.finding();
    var said =
        conversationNames
            ? in.conversation().since(member.priorRound(), finding)
            : new ConversationComments.Since(List.of(), List.of());
    var clearedNote =
        clearedNote(
            finding,
            member.id(),
            said.after(),
            in.inlineComments(),
            in.botIdentity(),
            in.writers());
    return new EntryFacts(
        isStillOpen(member, in.lineResolver(), in.renameTargets()),
        answeredRootComment(
            finding, member.id(), in.inlineComments(), in.botIdentity(), in.writers()),
        clearedNote,
        clearedNote != null
            || namedByClearDirective(finding, said.maybeAfter(), in.botIdentity(), in.writers()),
        namingDeclines(finding, directives),
        in.modelResolvedKeys()
            .contains(
                SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title())),
        conversationNames);
  }

  /**
   * Whether an earlier round's finding, whose flagged code is still in the diff, was fixed in place
   * by the change it suggested (#1066). An older round's finding has no model verdict, so without
   * this only a reply or a directive closed one whose anchor line survived the fix: adding a guard
   * above the flagged line leaves that line, and the finding, in the diff.
   *
   * <p>The test is the suggestion with the flagged code subtracted: the lines of {@code
   * suggestion_new} that {@code suggestion_old} does not carry, compared stripped. Every one must
   * be an added line of the finding's file now, beside the flagged code: within as many lines of
   * where its {@code suggestion_old} sits as the suggestion has ({@link
   * DiffLineResolver#addsEveryLineNear}), since the same guard added for another defect elsewhere
   * in the file says nothing about this one. At least one must hold {@link #MIN_FIX_LINE_CHARS}
   * non-whitespace characters. A false close is worse than a missed one, so a finding with no
   * suggestion or no flagged code to locate, a suggestion that only removes or reorders lines, one
   * made only of short lines, and a file renamed with no content change all stay held.
   */
  static boolean suggestedFixLanded(
      ReviewResponse.Finding finding,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets) {
    var fixLines = fixLines(finding);
    if (fixLines.isEmpty()) {
      return false;
    }
    var path = renameTargets.getOrDefault(finding.file(), finding.file());
    return !path.isBlank()
        && lineResolver.addsEveryLineNear(
            path,
            finding.suggestionOld(),
            finding.line(),
            fixLines,
            strippedLines(finding.suggestionNew()).size());
  }

  /**
   * Whether a finding whose flagged code left the diff was fixed by the replacement it suggested
   * (#1319): every line of {@code suggestion_new} that {@code suggestion_old} does not carry is an
   * added line of its file, anywhere in it, since there is no flagged code left to measure the
   * distance from. Held to the same bar as {@link #suggestedFixLanded}: one line of at least {@link
   * #MIN_FIX_LINE_CHARS} non-whitespace characters, and a file the pull request still changes.
   */
  static boolean replacementLanded(
      ReviewResponse.Finding finding,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets) {
    var fixLines = fixLines(finding);
    if (fixLines.isEmpty() || finding.file() == null) {
      return false;
    }
    var path = renameTargets.getOrDefault(finding.file(), finding.file());
    return !path.isBlank() && lineResolver.addsEveryLine(path, fixLines);
  }

  /**
   * The lines a finding's suggestion adds, stripped: {@code suggestion_new} less the lines of
   * {@code suggestion_old}; empty when none of them holds {@link #MIN_FIX_LINE_CHARS}
   * non-whitespace characters, since a lone brace says nothing about where it came from.
   */
  private static Set<String> fixLines(ReviewResponse.Finding finding) {
    var fixLines = new LinkedHashSet<>(strippedLines(finding.suggestionNew()));
    fixLines.removeAll(strippedLines(finding.suggestionOld()));
    if (fixLines.stream().noneMatch(line -> nonWhitespaceLength(line) >= MIN_FIX_LINE_CHARS)) {
      return Set.of();
    }
    return fixLines;
  }

  /** The non-blank lines of {@code text}, stripped, in order; empty for a null text. */
  private static Set<String> strippedLines(String text) {
    var lines = new LinkedHashSet<String>();
    if (text != null) {
      for (var line : text.split("\n", -1)) {
        var stripped = line.strip();
        if (!stripped.isEmpty()) {
          lines.add(stripped);
        }
      }
    }
    return lines;
  }

  private static int nonWhitespaceLength(String line) {
    return (int) line.codePoints().filter(c -> !Character.isWhitespace(c)).count();
  }

  /**
   * The root of the thread a standing decline was written on when it is the answered finding's own
   * thread by marker and own key or content ({@link #markerRootComment}), else {@code null}. A
   * thread found only by the title scan for pre-marker comments is not resolved or learned from on
   * that evidence alone (#958).
   */
  private static Long ownThreadRoot(OpenFinding answered, Long answeredRoot, BackstopInputs in) {
    var own =
        markerRootComment(answered.finding(), answered.id(), in.inlineComments(), in.botIdentity());
    return answeredRoot.equals(own) ? own : null;
  }

  private static HeldPrevious hold(OpenFinding target, String note) {
    return new HeldPrevious(
        new ReviewResult.PreviousFindingStatus(
            target.id(),
            STATUS_UNRESOLVED,
            note,
            new ReviewResult.EarlierRound(target.finding(), null)),
        target.finding());
  }

  /**
   * An entry that closes an open finding (#1066): its status, carrying its own thread's root
   * ({@link #markerRootComment}: its marker and own key or content, no reply required), so the
   * thread is resolved and the close is recorded.
   */
  private static HeldPrevious closed(
      OpenFinding target, String status, String note, BackstopInputs in) {
    var finding = target.finding();
    return new HeldPrevious(
        new ReviewResult.PreviousFindingStatus(
            EARLIER_ROUND_ID,
            status,
            note,
            new ReviewResult.EarlierRound(
                finding,
                markerRootComment(finding, target.id(), in.inlineComments(), in.botIdentity()))),
        finding);
  }

  /** An entry that accounts for a finding the backstop does not hold, under no round's id. */
  private static HeldPrevious settled(
      OpenFinding target, String status, String note, Long threadRootId) {
    return new HeldPrevious(
        new ReviewResult.PreviousFindingStatus(
            EARLIER_ROUND_ID,
            status,
            note,
            new ReviewResult.EarlierRound(target.finding(), threadRootId)),
        target.finding());
  }

  /**
   * The note an earlier round's decline is held open under, or {@code null} when the decline stands
   * (#947). One push-back, then defer, as {@link #recheckDeclines} does: only a lone write-capable
   * reply is weighed, and only while the re-check is enabled and there is reviewed code to weigh it
   * against. A premise that code contradicts is held under the contradiction's note. A "this cannot
   * run concurrently" premise on a concurrency finding that code does not contradict is held too:
   * on this path no model call weighs the reply against the finding, which on the effective
   * previous round is what catches the dispatch the diff does not show (a server that handles each
   * request on its own thread or goroutine), so the premise is not taken on faith until the
   * maintainer answers the push-back.
   */
  private String reopenedEarlierDecline(
      OpenFinding answered, Long rootId, BackstopInputs in, Supplier<String> code) {
    if (!declineRecheckEnabled || code == null) {
      return null;
    }
    var replies = humanReplies(rootId, in.inlineComments(), in.botIdentity(), in.writers());
    if (replies.size() != 1) {
      return null;
    }
    var reviewed = code.get();
    if (reviewed == null || reviewed.isBlank()) {
      return null;
    }
    var finding = answered.finding();
    var note =
        RebuttalContradiction.find(finding, replies.get(0), reviewed)
            .map(RebuttalContradiction.Contradiction::note)
            .or(
                () ->
                    RebuttalContradiction.unconfirmedPremise(finding, replies.get(0))
                        .map(
                            claim ->
                                RebuttalContradiction.heldPremiseNote(
                                    claim, reviewed, finding.file())))
            .orElse(null);
    if (note != null) {
      Log.infof(
          "Holding earlier-round finding '%s' (%s:%d) open: its decline was not upheld",
          LogSafe.oneLine(finding.title()), LogSafe.oneLine(finding.file()), finding.line());
    }
    return note;
  }

  /**
   * {@code response} with its {@code previous_findings_status} screened by {@link
   * ModelStatusScreen} (#1322): each status must echo the key of the finding the prompt listed
   * under its id ({@link #priorListing}), and a {@code resolved} is held to the finding's file
   * (#1319). The same instance when nothing changed.
   */
  static ReviewResponse screenModelStatuses(
      ReviewResponse response,
      ReviewContextLoader.ReviewContext ctx,
      DiffLineResolver lineResolver,
      BotIdentity botIdentity) {
    return screenModelStatuses(response, ctx, lineResolver, botIdentity, null);
  }

  /**
   * {@code response} screened as {@link #screenModelStatuses(ReviewResponse,
   * ReviewContextLoader.ReviewContext, DiffLineResolver, BotIdentity)} screens it, with the PR text
   * the review call was given.
   *
   * @param prText the PR title and description the review call was given, unfenced
   */
  static ReviewResponse screenModelStatuses(
      ReviewResponse response,
      ReviewContextLoader.ReviewContext ctx,
      DiffLineResolver lineResolver,
      BotIdentity botIdentity,
      String prText) {
    return ModelStatusScreen.forRound(ctx, lineResolver, botIdentity, prText).screen(response);
  }

  /**
   * {@code statuses} screened the way {@link #screenModelStatuses(ReviewResponse,
   * ReviewContextLoader.ReviewContext, DiffLineResolver, BotIdentity, String)} screens a
   * response's.
   *
   * @param prText the PR title and description the review call was given, unfenced
   */
  static List<ReviewResponse.PreviousFindingStatus> screenModelStatuses(
      List<ReviewResponse.PreviousFindingStatus> statuses,
      ReviewContextLoader.ReviewContext ctx,
      DiffLineResolver lineResolver,
      BotIdentity botIdentity,
      String prText) {
    return ModelStatusScreen.forRound(ctx, lineResolver, botIdentity, prText).screen(statuses);
  }

  /**
   * {@link #priorListing(ReviewContextLoader.ReviewContext, Supplier, BotIdentity, String)} with no
   * PR text known.
   */
  static PriorListing priorListing(
      ReviewContextLoader.ReviewContext ctx,
      Supplier<DiffLineResolver> lineResolver,
      BotIdentity botIdentity) {
    return priorListing(ctx, lineResolver, botIdentity, null);
  }

  /**
   * The findings the prompt lists by number this round ({@link PriorListing}), as {@link
   * #priorListing(List, Supplier, List, BotIdentity, VerifiedWriters, String)} lists them for
   * {@code ctx}.
   *
   * @param prText the PR title and description the review read, unfenced
   */
  static PriorListing priorListing(
      ReviewContextLoader.ReviewContext ctx,
      Supplier<DiffLineResolver> lineResolver,
      BotIdentity botIdentity,
      String prText) {
    return priorListing(
        ctx.priorAiResponses(),
        lineResolver,
        ctx.inlineComments(),
        botIdentity,
        ctx.verifiedWriters(),
        prText);
  }

  /**
   * {@link #priorListing(List, Supplier, List, BotIdentity, VerifiedWriters, String)} with no PR
   * text known, so no finding is listed for what the PR description no longer says.
   */
  static PriorListing priorListing(
      List<ReviewResponse> priorAiResponses,
      Supplier<DiffLineResolver> lineResolver,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    return priorListing(priorAiResponses, lineResolver, inlineComments, botIdentity, writers, null);
  }

  /**
   * The findings a follow-up round lists to the model by number (#1319): the effective previous
   * round's, then every finding an older round left open that could be fixed by now, so it gets a
   * status this round (#1316): first those whose file changed since the round that raised it, then
   * those for which that is not known ({@link DiffLineResolver.FileChange#UNKNOWN}, as past {@link
   * RoundFileChanges#MAX_COMPARISONS} round heads), or whose file is unchanged but another file
   * their title or description names changed ({@link NamedFiles}: a document fixed to match the
   * code). An older finding whose file and named files are unchanged is still open without asking:
   * no {@code resolved} could stand for it ({@link ModelStatusScreen}). One a maintainer answered
   * on its thread is weighed by the backstop and listed among the answered ones (#947), so it is
   * not listed either. Last come the older findings about the PR description that neither rule
   * lists, answered on their thread or not, whose quoted claims {@code prText} no longer holds
   * ({@link DescriptionClaims#withdrawn}, #1701): the author fixed the description, not the file,
   * so a {@code resolved} can stand for them. Coming last, they renumber nothing the other rules
   * list. Read only from the stored rounds, the diff and the PR text, so the prompt, the screen and
   * the verdict list the same findings when they are given the same text.
   *
   * @param priorAiResponses every completed prior round's parsed response, newest first
   * @param lineResolver the review's diff, read only when an older round left something open
   * @param prText the PR title and description the review read, unfenced; {@code null} when not
   *     known
   */
  static PriorListing priorListing(
      List<ReviewResponse> priorAiResponses,
      Supplier<DiffLineResolver> lineResolver,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers,
      String prText) {
    var effective = effectivePreviousFindings(priorAiResponses);
    var findings = new ArrayList<>(effective);
    var rounds =
        new ArrayList<>(
            Collections.nCopies(effective.size(), effectivePreviousRoundIndex(priorAiResponses)));
    if (priorAiResponses != null && !priorAiResponses.isEmpty()) {
      var replay = replayRounds(toChronological(priorAiResponses));
      var effectiveKeys = new HashSet<String>();
      replay.reportedRound().forEach(finding -> effectiveKeys.add(findingKey(finding)));
      // One list per tier, in listing order, each in the replay's order; the last is not listed.
      var tiers = Stream.generate(ArrayList<OpenFinding>::new).limit(NOT_LISTED + 1L).toList();
      // The PR text is read once for the listing, however many findings it is asked about.
      var withdrawn = DescriptionClaims.withdrawnIn(prText);
      for (var entry : replay.open().entrySet()) {
        var open = entry.getValue();
        if (!effectiveKeys.contains(entry.getKey()) || isUnrecorded(priorAiResponses, open)) {
          tiers
              .get(listingTier(open, lineResolver, inlineComments, botIdentity, writers, withdrawn))
              .add(open);
        }
      }
      for (var tier : tiers.subList(0, NOT_LISTED)) {
        for (var open : tier) {
          findings.add(open.finding());
          rounds.add(open.priorRound());
        }
      }
    }
    return new PriorListing(findings, rounds, effective.size());
  }

  // The tiers priorListing lists an older round's open finding in, in listing order. An int, not
  // an enum: a type of its own would take FollowUpAnalyzer past Sonar's 20 class dependencies.

  /** Its file changed since the round that raised it. */
  private static final int FILE_CHANGED = 0;

  /** Whether its file changed is not known, or another file it names changed (#1316). */
  private static final int MAY_HAVE_CHANGED = 1;

  /** The PR text no longer holds what it quotes from it (#1701). */
  private static final int CLAIM_WITHDRAWN = 2;

  /** No {@code resolved} could stand for it: still open without asking. The last tier. */
  private static final int NOT_LISTED = 3;

  /**
   * Which tier {@code open} is listed in. A finding a maintainer answered on its own thread is
   * listed only for a withdrawn claim: otherwise the backstop weighs the reply (#947).
   */
  private static int listingTier(
      OpenFinding open,
      Supplier<DiffLineResolver> lineResolver,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers,
      Predicate<ReviewResponse.Finding> withdrawn) {
    var finding = open.finding();
    if (answeredRootComment(finding, open.id(), inlineComments, botIdentity, writers) == null) {
      var resolver = lineResolver.get();
      var change = resolver.fileChangeSince(open.priorRound(), finding.file());
      if (change == DiffLineResolver.FileChange.CHANGED) {
        return FILE_CHANGED;
      }
      if (change == DiffLineResolver.FileChange.UNKNOWN
          || NamedFiles.changedSince(open.priorRound(), finding, resolver)) {
        return MAY_HAVE_CHANGED;
      }
    }
    return withdrawn.test(finding) ? CLAIM_WITHDRAWN : NOT_LISTED;
  }

  /**
   * {@link #listedPreviousFindings(ReviewContextLoader.ReviewContext, DiffLineResolver,
   * BotIdentity, String)} with no PR text known.
   */
  static List<ReviewResponse.Finding> listedPreviousFindings(
      ReviewContextLoader.ReviewContext ctx,
      DiffLineResolver lineResolver,
      BotIdentity botIdentity) {
    return listedPreviousFindings(ctx, lineResolver, botIdentity, null);
  }

  /**
   * The findings {@link #priorListing} lists for {@code ctx}, in listing order (id = index + 1).
   *
   * @param prText the PR title and description the review read, unfenced
   */
  static List<ReviewResponse.Finding> listedPreviousFindings(
      ReviewContextLoader.ReviewContext ctx,
      DiffLineResolver lineResolver,
      BotIdentity botIdentity,
      String prText) {
    return priorListing(ctx, () -> lineResolver, botIdentity, prText).findings();
  }

  /**
   * The model's statuses on the effective previous round's findings: {@code statuses} without those
   * on an older round's finding the prompt numbered after them ({@link
   * PriorListing#ofEffectiveRound}).
   *
   * @param prText the PR title and description the review read, unfenced
   */
  static List<ReviewResponse.PreviousFindingStatus> effectiveRoundStatuses(
      ReviewContextLoader.ReviewContext ctx,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      BotIdentity botIdentity,
      String prText) {
    return priorListing(ctx, ctx::lineResolver, botIdentity, prText).ofEffectiveRound(statuses);
  }

  /**
   * The model's {@code resolved} statuses on an older round's finding the prompt numbered, each
   * under {@link #EARLIER_ROUND_ID} with that finding's key ({@link
   * PriorListing#earlierRoundResolutions}), for the backstop ({@link #heldPreviousFindings}).
   *
   * @param prText the PR title and description the review read, unfenced
   */
  static List<ReviewResponse.PreviousFindingStatus> earlierRoundResolutions(
      ReviewContextLoader.ReviewContext ctx,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      BotIdentity botIdentity,
      String prText) {
    return priorListing(ctx, ctx::lineResolver, botIdentity, prText)
        .earlierRoundResolutions(statuses);
  }

  /**
   * {@code olderAiResponses} without the findings {@code listing} numbers after the effective
   * round's, matched as the "answered in earlier rounds" section matches a finding, by its file and
   * title ({@link #answeredIdentity}): the rounds that section is built from. A finding answered on
   * its thread that the listing numbers because the PR text dropped what it quotes (#1701) is
   * reported on, so that section, which tells the model not to report on what it lists, must not
   * list it, nor another copy of it on another line, which it would show with the same thread. The
   * same list when nothing is left out.
   */
  static List<ReviewResponse> withoutNumbered(
      List<ReviewResponse> olderAiResponses, PriorListing listing) {
    var numbered = new HashSet<String>();
    for (var id = listing.effective(); id < listing.findings().size(); id++) {
      numbered.add(answeredIdentity(listing.findings().get(id)));
    }
    if (olderAiResponses.stream()
        .flatMap(round -> round.findings().stream())
        .noneMatch(finding -> numbered.contains(answeredIdentity(finding)))) {
      return olderAiResponses;
    }
    return olderAiResponses.stream()
        .map(
            round ->
                round.withFindings(
                    round.findings().stream()
                        .filter(finding -> !numbered.contains(answeredIdentity(finding)))
                        .toList()))
        .toList();
  }

  /**
   * What the "answered in earlier rounds" section reads a finding by: its file and title, the
   * thread it shows being found by title ({@link #answeredRootComment(ReviewResponse.Finding, List,
   * BotIdentity, VerifiedWriters)}).
   */
  private static String answeredIdentity(ReviewResponse.Finding finding) {
    return finding.file() + "#" + finding.title();
  }

  /**
   * The numbered entries of the older rounds' findings {@code listing} lists after the effective
   * round's (#1319), each under its listing id and key, or an empty string when there are none. The
   * model reports on them in {@code previous_findings_status} like any listed finding.
   */
  static String formatEarlierListed(PriorListing listing) {
    var findings = listing.findings();
    if (findings.size() == listing.effective()) {
      return "";
    }
    var sb =
        new StringBuilder(
            """

            Raised in earlier rounds and still open, possibly fixed since — report each in \
            previous_findings_status under its number and key:
            """);
    for (var id = listing.effective() + 1; id <= findings.size(); id++) {
      appendNumberedEntry(sb, id, findings.get(id - 1));
    }
    return sb.toString();
  }

  /**
   * Whether a finding's flagged code is still in the current diff, resolving a renamed-and-edited
   * file to its rename target as {@link #hasVanished} does. A content-identical pure rename (blank
   * target) leaves the anchor resolvable at neither path but the finding unchanged, so it counts as
   * present — the same way {@link #addUnreportedVanished} keeps it {@code unresolved}.
   *
   * <p>The {@code file() == null} guard is defensive: {@link #backstopEntry} only passes open
   * findings, and {@link #addOpenFindings} admits a finding to the open set only when {@link
   * #findingKey} is non-null — which it never is for a null-file finding — so no production caller
   * can reach it with a null file. Package-private (not {@code private}) so that contract can be
   * pinned directly by a unit test rather than left as an unreachable branch.
   */
  static boolean isStillPresent(
      ReviewResponse.Finding finding,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets) {
    if (finding.file() == null) {
      return false;
    }
    var currentPath = renameTargets.getOrDefault(finding.file(), finding.file());
    if (currentPath.isBlank()) {
      return true;
    }
    return lineResolver.isFindingStillPresent(finding, currentPath);
  }

  /**
   * Whether an open finding is still there: its file is unchanged since the round that raised it
   * (#1319), whatever its anchor reads, or its flagged code is still in the diff ({@link
   * #isStillPresent}). An anchor that did not match in its own round, or that runs past what the
   * patch shows, cannot make a finding on an unchanged file read as gone (#1318).
   */
  private static boolean isStillOpen(
      OpenFinding open, DiffLineResolver lineResolver, Map<String, String> renameTargets) {
    return unchangedSince(open.priorRound(), open.finding(), lineResolver)
        || isStillPresent(open.finding(), lineResolver, renameTargets);
  }

  /**
   * Whether {@code finding}'s file holds the same content as at the head of the prior round at
   * {@code priorRound} (newest first), the round that raised it (#1319).
   */
  static boolean unchangedSince(
      int priorRound, ReviewResponse.Finding finding, DiffLineResolver lineResolver) {
    return lineResolver.fileChangeSince(priorRound, finding.file())
        == DiffLineResolver.FileChange.UNCHANGED;
  }

  /**
   * A still-open prior finding, the 1-based id it carried within the round that raised it, that
   * round's position (oldest first), and the same round's position among the prior rounds newest
   * first, the order {@link DiffLineResolver#fileChangeSince} reads (#1319).
   */
  private record OpenFinding(ReviewResponse.Finding finding, int id, int round, int priorRound) {}

  private static void addOpenFindings(
      Map<String, OpenFinding> open,
      List<ReviewResponse.Finding> findings,
      int round,
      int priorRound) {
    for (var i = 0; i < findings.size(); i++) {
      var key = findingKey(findings.get(i));
      if (key != null) {
        open.put(key, new OpenFinding(findings.get(i), i + 1, round, priorRound));
      }
    }
  }

  /**
   * Removes the findings a following round closed: resolved, justified or superseded ({@link
   * #closesStoredFinding}). An unresolved or unrecognized verdict from an intermediate round leaves
   * the finding open.
   */
  private static void closeAddressed(
      Map<String, OpenFinding> open,
      List<ReviewResponse.Finding> reportedRound,
      List<ReviewResponse.PreviousFindingStatus> statuses) {
    removeReferenced(open, reportedRound, statuses, FollowUpAnalyzer::closesStoredFinding);
  }

  /**
   * Removes the findings the current round accounted for with a recognized verdict
   * (resolved/justified are addressed; a reported unresolved is already held by the model gate). An
   * unrecognized verdict does not count as accounting for the finding, so the backstop still holds
   * it.
   */
  private static void closeReported(
      Map<String, OpenFinding> open,
      List<ReviewResponse.Finding> reportedRound,
      List<ReviewResponse.PreviousFindingStatus> statuses) {
    removeReferenced(open, reportedRound, statuses, status -> isRecognizedStatus(status.status()));
  }

  private static void removeReferenced(
      Map<String, OpenFinding> open,
      List<ReviewResponse.Finding> reportedRound,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      Predicate<ReviewResponse.PreviousFindingStatus> closesFinding) {
    if (statuses == null) {
      return;
    }
    for (var status : statuses) {
      if (!closesFinding.test(status)) {
        continue;
      }
      var id = status.id();
      if (id >= 1 && id <= reportedRound.size()) {
        var key = findingKey(reportedRound.get(id - 1));
        if (key != null) {
          open.remove(key);
        }
      }
    }
  }

  /**
   * The verdicts that <em>close</em> a finding an intermediate round reported on — resolved or
   * justified. A reported {@code unresolved} keeps it open here (it is held by the model gate, and
   * an intermediate round may yet drop it); {@link #isRecognizedStatus} is the wider current-round
   * predicate that also treats {@code unresolved} as accounted-for.
   */
  private static boolean isAddressedVerdict(String status) {
    return STATUS_RESOLVED.equalsIgnoreCase(status) || STATUS_JUSTIFIED.equalsIgnoreCase(status);
  }

  /**
   * The stored statuses that close a finding for every later round: the addressed verdicts, and a
   * {@code superseded} the bot wrote. A round stores its final statuses (#1409), so a {@code
   * superseded} there is the code's finding that the flagged code had left the diff at that round's
   * head; replaying it as open made the next round supersede, name and count the finding again.
   *
   * <p>Only the bot's own: a {@code superseded} carries {@link #SUPERSEDED_NOTE} when {@link
   * #supersedeVanished} wrote it, and the text has not changed since the status exists. That makes
   * the text a contract with the rounds already stored: reworded, every close the bot stored under
   * the old text would be read as the model's and its finding reopened. Blanks around it are set
   * aside. A round stored by an earlier release can hold one the model answered, with the model's
   * note, for a finding whose code never left the diff; read as a close it took an open blocker out
   * of every later round. That one keeps the finding open, and the backstop then judges it by the
   * code as it judges any open finding.
   */
  static boolean closesStoredFinding(ReviewResponse.PreviousFindingStatus status) {
    return isAddressedVerdict(status.status())
        || (STATUS_SUPERSEDED.equalsIgnoreCase(status.status())
            && status.note() != null
            && SUPERSEDED_NOTE.equals(status.note().strip()));
  }

  /**
   * Content identity for cross-round dedup and status-to-finding matching: file, line, and title. A
   * null file yields no key — {@link DiffLineResolver#isFindingPresent} could not place it in the
   * diff anyway.
   *
   * <p>The line is the discriminator, deliberately NOT the {@code suggestion_old} anchor. Keying on
   * the line distinguishes two genuinely-distinct findings that share a file and title but sit at
   * different lines — e.g. a generic anchor like {@code return null;} flagged under one title at
   * two sites — so neither evicts the other from the open set; collapsing them would drop a
   * still-open silent finding and let APPROVE sail over it (the missed hold). The cost is that one
   * finding re-raised at a <em>drifted</em> line is keyed twice and held twice — a duplicate,
   * over-count in the "Still present" summary. That is accepted on purpose: a drifted re-raise and
   * two distinct same-anchor findings present the identical signal (same file+title, different
   * line), so any key that deduplicates the former necessarily collapses the latter, and an
   * over-count is the safe direction where a missed hold is not. (The anchor is still used for
   * <em>presence</em> via {@link DiffLineResolver#isFindingPresent}; it just does not define
   * identity.)
   */
  private static String findingKey(ReviewResponse.Finding finding) {
    if (finding.file() == null) {
      return null;
    }
    return finding.file() + '\0' + finding.line() + '\0' + finding.title();
  }

  /**
   * A model-reported status counts as the model accounting for a finding only when it is one of the
   * contract's recognized values (resolved / justified / unresolved, case-insensitively). Any other
   * value — empty, null, a typo, or an out-of-vocabulary word like {@code "wontfix"} — must fall
   * through to the backstop: otherwise a still-open finding with an unrecognized status escapes
   * BOTH the backstop (its id is present in {@code reportedIds}) AND the {@link #hasUnresolved}
   * gate (its value is not {@code "unresolved"}), re-introducing the silent approve-over-open the
   * backstop exists to stop. {@code unresolved} stays in the set so the backstop never
   * double-counts an item the gate already holds via the model's own status.
   */
  private static boolean isRecognizedStatus(String status) {
    return status != null && RECOGNIZED_STATUSES.contains(status.toLowerCase(Locale.ROOT));
  }

  /**
   * File of each prior finding keyed by its 1-based listed number — the id space the model's {@code
   * previous_findings_status} entries reference. Lets the multi-call merge accept a
   * "resolved"/"justified" claim only from a batch whose diff slice actually contained the
   * finding's file.
   */
  public Map<Integer, String> previousFindingFilesById(String previousAiResponseJson) {
    return previousFindingFilesById(parsePreviousFindings(previousAiResponseJson));
  }

  /** Same as the JSON overload, using findings already deserialized for this review. */
  public Map<Integer, String> previousFindingFilesById(List<ReviewResponse.Finding> previous) {
    var filesById = new HashMap<Integer, String>();
    if (previous == null) {
      return filesById;
    }
    for (var i = 0; i < previous.size(); i++) {
      filesById.put(i + 1, previous.get(i).file());
    }
    return filesById;
  }

  private List<ReviewResponse.Finding> parsePreviousFindings(String aiResponseJson) {
    return parseResponse(aiResponseJson).findings();
  }

  /**
   * Deserializes every prior round's persisted AI response (newest first), once per review. Missing
   * or unparseable entries become empty responses so callers can share one list without re-parsing.
   */
  public List<ReviewResponse> parsePreviousResponses(List<String> priorAiResponseJsons) {
    if (priorAiResponseJsons == null || priorAiResponseJsons.isEmpty()) {
      return List.of();
    }
    return List.copyOf(priorAiResponseJsons.stream().map(this::parseResponse).toList());
  }

  /**
   * Full persisted previous response, with empty (never null) findings and statuses on a missing or
   * unusable input — the backstop replay needs both lists, and the compact constructor of {@link
   * ReviewResponse} guarantees non-null copies. Never returns null: a stored body that is the JSON
   * literal {@code null} is syntactically valid, so Jackson returns Java null without throwing, and
   * callers copy the result into immutable collections that reject null elements.
   */
  ReviewResponse parseResponse(String aiResponseJson) {
    if (aiResponseJson == null || aiResponseJson.isBlank()) {
      return EMPTY_RESPONSE;
    }
    try {
      var parsed = mapper.readValue(aiResponseJson, ReviewResponse.class);
      if (parsed == null) {
        Log.warn("Previous AI response deserialized to null, falling back to review body context");
        return EMPTY_RESPONSE;
      }
      return parsed;
    } catch (JacksonException e) {
      Log.warn("Could not parse previous AI response, falling back to review body context", e);
      return EMPTY_RESPONSE;
    }
  }

  /**
   * Fallback context built from the last bot review body, for sessions without a persisted AI
   * response. The body carries no structured findings, so this is best-effort only — and a body the
   * bot generated about its own verdict carries nothing at all, so it is dropped rather than
   * offered to the model as a prior finding ({@link #isSelfAuthoredStatusBody}).
   */
  public String buildPreviousFindingsContext(
      List<GitHubReviewClient.ReviewResponse> priorReviews, BotIdentity botIdentity) {
    if (priorReviews == null || priorReviews.isEmpty()) return "";

    var lastBotReview =
        priorReviews.stream()
            .filter(r -> botIdentity.matches(r.user().login()))
            .reduce((first, second) -> second);

    if (lastBotReview.isEmpty()) return "";

    // The prompt template provides the lead-in sentence; emit only the review body
    var body = lastBotReview.get().body();
    if (body == null || isSelfAuthoredStatusBody(body)) {
      return "";
    }
    return withoutClosedFindingNames(VerdictDigest.without(body));
  }

  /** {@code index} advanced past the run of lines from it that satisfy {@code matching}. */
  private static int skipWhile(List<String> lines, int index, Predicate<String> matching) {
    var at = index;
    while (at < lines.size() && matching.test(lines.get(at))) {
      at++;
    }
    return at;
  }

  /**
   * The body with closed names, still-open names ({@link OpenFindingNames}, #1436), consolidated
   * delta counts and the bot's sentence on clearing an item with no thread removed, wherever they
   * sit.
   *
   * <p>{@link #isSelfAuthoredStatusBody} only recognizes a body the section <em>leads</em>, which
   * is the no-new-findings shape. A body that also carries findings opens with those instead, so it
   * is offered to the model as prior review content — and the section rides along inside it, naming
   * findings this round just <em>closed</em> under a prompt that asks which prior issues are still
   * unresolved. That re-opens every one of them, which is #455's failure mode arriving one section
   * lower than the leading-line check looks.
   *
   * <p>The section's own shape is consumed in order — the lead-in, the blank under it, its
   * contiguous bullets, and the blank after them — rather than any run of blanks and bullets. The
   * looser form ate an unrelated bullet paragraph that merely followed the section, because it
   * crossed the separating blank and carried on through the next list. A blank line is put back
   * when content follows, so removing the section cannot join two paragraphs that were separate.
   */
  static String withoutClosedFindingNames(String body) {
    var lines = withoutClearingInstruction(body.lines().toList());
    // A line in a fenced block is code a finding quotes, never a line of the bot's own.
    var code = PostedFences.inCode(lines);
    var out = new ArrayList<String>(lines.size());
    var index = 0;
    while (index < lines.size()) {
      var next = code.get(index) ? index : afterOwnSection(lines, code, index);
      if (next > index) {
        index = next;
        if (!out.isEmpty() && index < lines.size()) {
          out.add("");
        }
      } else if (!code.get(index) && lines.get(index).strip().equals(ReadBackMarkers.STATUS)) {
        index++;
      } else {
        out.add(lines.get(index));
        index++;
      }
    }
    return String.join("\n", out).strip();
  }

  /**
   * The first line after the section of the bot's own that opens at {@code index}, a line outside
   * code, with the blank lines under the section; {@code index} when no section opens there. The
   * marked section ends at its closing marker outside code: one quoted in a block inside the
   * section is code.
   */
  private static int afterOwnSection(List<String> lines, BitSet code, int index) {
    var current = lines.get(index).strip();
    if (current.equals(ReadBackMarkers.PREVIOUS_START)) {
      var end = index;
      while (end < lines.size()
          && (code.get(end) || !lines.get(end).strip().equals(ReadBackMarkers.PREVIOUS_END))) {
        end++;
      }
      return skipWhile(lines, Math.min(end + 1, lines.size()), String::isBlank);
    }
    var deltaEnd = FollowUpDeltaSummary.endOfSection(lines, index);
    if (deltaEnd > index) {
      return skipWhile(lines, deltaEnd, String::isBlank);
    }
    if (isNamedListLeadIn(current)) {
      var end = skipWhile(lines, index + 1, String::isBlank);
      end = skipWhile(lines, end, line -> line.strip().startsWith("- "));
      return skipWhile(lines, end, String::isBlank);
    }
    return index;
  }

  /**
   * {@code lines} without the bot's sentence on clearing an item with no thread ({@link
   * OpenFindingNames#clearingInstruction}) and the blank lines under it. The sentence in a fenced
   * block is quoted code and stays.
   */
  private static List<String> withoutClearingInstruction(List<String> lines) {
    var code = PostedFences.inCode(lines);
    var kept = new ArrayList<String>(lines.size());
    var index = 0;
    while (index < lines.size()) {
      if (!code.get(index) && OpenFindingNames.isClearingInstruction(lines.get(index).strip())) {
        index = skipWhile(lines, index + 1, String::isBlank);
      } else {
        kept.add(lines.get(index));
        index++;
      }
    }
    return kept;
  }

  /** Whether {@code line} opens a section naming previous findings, closed or still open. */
  private static boolean isNamedListLeadIn(String line) {
    return line.startsWith(ClosedFindingNames.REVIEW_BODY_LEAD_IN)
        || line.startsWith(OpenFindingNames.REVIEW_BODY_LEAD_IN);
  }

  /**
   * Whether a bot review body is the bot's own verdict prose rather than review content. The prompt
   * frames whatever this fallback returns as "the following issues were flagged in the previous
   * review … determine if each is resolved, unresolved, or justified", so a sentence the bot wrote
   * about its own verdict would be handed back to it as an issue to account for, and re-counted
   * every round (#455). The bot must never treat its own output as its input.
   *
   * <p>Recognition is by the body's first non-blank line: a {@link ReadBackMarkers} line, or, for a
   * body posted before the markers existed (#1260), the producers' own English constants — the
   * unresolved-previous status sentence, the closed-findings section (#737), the clean-review
   * message, the two CI-hold notices, and the partial-review banner — so the check cannot drift
   * from the text it recognizes. The closed-findings section is the sharpest case of the rule: it
   * names findings the round has just <em>closed</em>, so feeding it back as prior findings would
   * re-open every one of them. A body a human (or an older, findings-carrying review) wrote starts
   * with none of them and is preserved.
   */
  static boolean isSelfAuthoredStatusBody(String body) {
    var first =
        VerdictDigest.without(body)
            .lines()
            .map(String::strip)
            .filter(line -> !line.isEmpty())
            .findFirst();
    if (first.isEmpty()) {
      return true;
    }
    var line = first.get();
    return line.equals(ReadBackMarkers.STATUS)
        || line.equals(ReadBackMarkers.PREVIOUS_START)
        || ReviewResult.isUnresolvedPreviousMessage(line)
        || FollowUpDeltaSummary.isDeltaHeading(line)
        || isNamedListLeadIn(line)
        || line.startsWith(ReviewResult.NO_ISSUES_CI_PENDING_LEAD_IN)
        || line.startsWith(ReviewResult.NO_ISSUES_CI_UNREADABLE_LEAD_IN)
        || line.startsWith(ReviewResult.TRUNCATION_NOTICE_LEAD_IN)
        || line.startsWith(ReviewResult.PRIOR_ROUNDS_UNREADABLE_LEAD_IN)
        || line.startsWith(ZERO_ISSUES_FIRST_LINE);
  }

  /**
   * First line of {@link PrSummaryGenerator#ZERO_ISSUES_MESSAGE} — the clean-review celebration.
   */
  private static final String ZERO_ISSUES_FIRST_LINE =
      PrSummaryGenerator.ZERO_ISSUES_MESSAGE.lines().findFirst().orElse("");

  /**
   * Converts AI response's previous_findings_status into ReviewResult statuses, keeping only the
   * recognized values (resolved / justified / unresolved) plus the synthetic {@link
   * #STATUS_SUPERSEDED} that {@link #supersedeVanished} rewrites in. An unrecognized status is
   * meaningless noise that no count or gate acts on, and for a still-open finding the backstop
   * already emits a synthetic {@code "unresolved"} for that id — passing the raw value through too
   * would leave two entries with the same id in the result. Dropping it keeps {@code
   * previousStatuses} one-per-id and matches the backstop's recognized-status contract.
   */
  public List<ReviewResult.PreviousFindingStatus> toStatuses(
      List<ReviewResponse.PreviousFindingStatus> aiStatuses) {
    if (aiStatuses == null) return List.of();

    return aiStatuses.stream()
        .filter(
            s -> isRecognizedStatus(s.status()) || STATUS_SUPERSEDED.equalsIgnoreCase(s.status()))
        .map(s -> new ReviewResult.PreviousFindingStatus(s.id(), s.status(), s.note()))
        .toList();
  }

  /** Checks if there are any unresolved findings that should be re-flagged. */
  public boolean hasUnresolved(List<ReviewResult.PreviousFindingStatus> statuses) {
    return statuses.stream().anyMatch(s -> STATUS_UNRESOLVED.equalsIgnoreCase(s.status()));
  }
}
