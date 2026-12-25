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
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLException;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jboss.logging.Logger;

/**
 * Resolves the GitHub threads of the findings a round closed, and says which it could not, so their
 * rows keep the close unfinished and the next round tries again (#1437). {@link ReviewPublisher}
 * builds and owns it. Best-effort: the review outcome is already posted when this runs.
 *
 * <p>Every thread it resolves is logged by its finding's key, never by the finding's text. A
 * finding the round closed whose thread is not found is logged by its {@code path:line} and status
 * (#1761).
 */
final class AddressedThreads {

  /** A finding closed before this round, with the roots of its threads that may still be open. */
  record Left(String key, Set<Long> rootIds) {}

  /**
   * What the round closed.
   *
   * @param previousFindings the effective previous round's findings, the id space of {@code
   *     statuses}
   * @param statuses the round's final statuses ({@link ReviewResult#previousStatuses})
   * @param left the threads earlier closes left ({@link LeftOutRows})
   * @param withoutDiff the changed files GitHub gave no diff for ({@link #withoutDiff})
   */
  record Closes(
      List<ReviewResponse.Finding> previousFindings,
      InlineComments inlineComments,
      List<ReviewResult.PreviousFindingStatus> statuses,
      List<Left> left,
      Set<String> withoutDiff) {}

  /**
   * The changed files of {@code files} that GitHub lists without a diff, a renamed one under its
   * old name too, as the findings on it are stored.
   */
  static Set<String> withoutDiff(List<GitHubPullRequestClient.FileDiff> files) {
    return files.stream()
        .filter(file -> file.patch() == null && !"removed".equals(file.status()))
        .flatMap(file -> Stream.of(file.filename(), file.previousFilename()))
        .filter(Objects::nonNull)
        .collect(Collectors.toSet());
  }

  /**
   * What became of the threads.
   *
   * @param refusedRoots the visible root comments of threads GitHub refused to resolve (#1441)
   * @param unresolvedKeys the closed findings whose thread may still be open and is worth another
   *     try: GitHub could not be asked, or the finding's thread could not be looked for
   */
  record Outcome(List<String> refusedRoots, Set<String> unresolvedKeys) {
    static final Outcome NONE = new Outcome(List.of(), Set.of());
  }

  /**
   * One closed finding's thread.
   *
   * @param reply whether a conversation directive cleared the finding, so its thread gets a reply
   * @param closed the finding's {@code path:line} and the status the round closed it with, for the
   *     log; {@code null} when an earlier round closed it and left the thread
   */
  private record Target(String key, Long rootId, boolean reply, String closed) {

    /** A thread an earlier round left. */
    static Target left(String key, Long rootId) {
      return new Target(key, rootId, false, null);
    }

    boolean retried() {
      return closed == null;
    }
  }

  /** What the threads tried so far came to. */
  private static final class Tried {
    private final List<String> refusedRoots = new ArrayList<>();
    private final List<String> resolvedKeys = new ArrayList<>();
    private final Set<String> unresolvedKeys = new LinkedHashSet<>();
    private final List<String> notFound = new ArrayList<>();

    /** Notes a finding with no thread, once: a retry of it says nothing new. */
    void notFound(Target target) {
      if (!target.retried()) {
        notFound.add(target.closed());
      }
    }

    Outcome outcome() {
      return new Outcome(refusedRoots, unresolvedKeys);
    }
  }

  private final ReviewThreadService threadService;
  private final FollowUpAnalyzer followUpAnalyzer;
  private final BotIdentity botIdentity;

  AddressedThreads(
      ReviewThreadService threadService,
      FollowUpAnalyzer followUpAnalyzer,
      BotIdentity botIdentity) {
    this.threadService = threadService;
    this.followUpAnalyzer = followUpAnalyzer;
    this.botIdentity = botIdentity;
  }

  /**
   * Resolves the open threads of the findings {@code closes} names.
   *
   * @param clearReply posts, by the root comment's id, the reply a thread gets before it is
   *     resolved when a conversation directive cleared its finding (#714)
   */
  Outcome resolve(
      String auth, ReviewOrchestrator.ReviewRequest req, Closes closes, LongConsumer clearReply) {
    var tried = new Tried();
    var located = new ArrayList<Target>();
    for (var target : targets(closes)) {
      if (target.rootId() != null) {
        located.add(target);
        continue;
      }
      tried.notFound(target);
      if (worthAnotherLook(target, closes.inlineComments())) {
        tried.unresolvedKeys.add(target.key());
      }
    }
    if (!located.isEmpty()) {
      resolveLocated(auth, req, located, clearReply, tried);
    }
    logOutcome(req, tried, closes.left().stream().map(Left::key).collect(Collectors.toSet()));
    logNotFound(req, tried.notFound, closes.inlineComments().complete());
    return tried.outcome();
  }

  /**
   * Whether a thread that was not found may be found next round. A read of the comments that failed
   * does not say the finding has none. One cut off at the page limit does not either, but the next
   * is cut off too: the next round looks once more, by the thread the finding's row may know, and
   * that is the last time.
   */
  private static boolean worthAnotherLook(Target target, InlineComments comments) {
    return comments.failed() || (!comments.complete() && !target.retried());
  }

  /** Tries each of {@code located} in turn; a failure other than a refusal ends the attempts. */
  private void resolveLocated(
      String auth,
      ReviewOrchestrator.ReviewRequest req,
      List<Target> located,
      LongConsumer clearReply,
      Tried tried) {
    var next = 0;
    try {
      var threads =
          threadService.threadsByRootComment(auth, req.owner(), req.repo(), req.prNumber());
      for (; next < located.size(); next++) {
        var target = located.get(next);
        var thread = threads.get(target.rootId());
        if (thread == null) {
          tried.notFound(target);
        } else if (!thread.resolved()) {
          if (target.reply()) {
            clearReply.accept(target.rootId());
          }
          resolveUnlessRefused(auth, req, target.key(), thread, tried);
        }
      }
    } catch (RuntimeException e) {
      Log.warn("Failed to resolve addressed review threads (continuing)", e);
      located.subList(next, located.size()).stream()
          .map(Target::key)
          .forEach(tried.unresolvedKeys::add);
    }
  }

  /**
   * Resolves one thread; a refusal is logged with GitHub's reason and costs only that thread. Only
   * a throttle or a resolve GitHub did not confirm is worth another try: any other refusal answers
   * the same next round.
   */
  private void resolveUnlessRefused(
      String auth,
      ReviewOrchestrator.ReviewRequest req,
      String key,
      ReviewThreadService.ThreadRef thread,
      Tried tried) {
    try {
      if (threadService.resolve(auth, thread.id())) {
        tried.resolvedKeys.add(key);
      } else {
        tried.unresolvedKeys.add(key);
      }
    } catch (GitHubGraphQLException e) {
      if (thread.visibleRootId() != null) {
        tried.refusedRoots.add(thread.visibleRootId());
      }
      if (e.isThrottled()) {
        tried.unresolvedKeys.add(key);
      }
      Log.warnf(
          "GitHub refused to resolve review thread %s on %s/%s #%d: %s%s",
          thread.id(),
          req.owner(),
          req.repo(),
          req.prNumber(),
          e.refusal(),
          e.isNotPermitted()
              ? " (the App needs " + ReviewThreadService.RESOLVE_PERMISSION + ")"
              : "");
    }
  }

  /**
   * Names the closed findings by key, so a thread the bot resolved can be traced to its round. A
   * thread that may still be open is warned about in the round that closed its finding, not again
   * for each round that tries it ({@code retried}).
   */
  private static void logOutcome(
      ReviewOrchestrator.ReviewRequest req, Tried tried, Set<String> retried) {
    if (!tried.resolvedKeys.isEmpty()) {
      Log.infof(
          "Resolved %d addressed review thread(s) on %s/%s #%d: finding key(s) %s",
          tried.resolvedKeys.size(),
          req.owner(),
          req.repo(),
          req.prNumber(),
          String.join(", ", new LinkedHashSet<>(tried.resolvedKeys)));
    }
    if (!tried.unresolvedKeys.isEmpty()) {
      Log.logf(
          retried.containsAll(tried.unresolvedKeys) ? Logger.Level.DEBUG : Logger.Level.WARN,
          "%d closed finding(s) on %s/%s #%d may still have an open thread; the next review tries"
              + " again: finding key(s) %s",
          tried.unresolvedKeys.size(),
          req.owner(),
          req.repo(),
          req.prNumber(),
          String.join(", ", tried.unresolvedKeys));
    }
  }

  /**
   * Names what the round closed and found no thread for, in one line. An item that was only listed
   * in the summary never had one, so this is no warning.
   */
  private static void logNotFound(
      ReviewOrchestrator.ReviewRequest req, List<String> notFound, boolean allCommentsRead) {
    if (!notFound.isEmpty()) {
      Log.infof(
          "No review thread found for %d closed finding(s) on %s/%s #%d%s: %s",
          notFound.size(),
          req.owner(),
          req.repo(),
          req.prNumber(),
          allCommentsRead ? "" : ", whose review comments could not all be read",
          String.join(", ", notFound));
    }
  }

  /** The threads of what the round closed, then of what earlier closes left. */
  private List<Target> targets(Closes closes) {
    var targets = new ArrayList<>(closedNow(closes));
    for (var left : closes.left()) {
      if (left.rootIds().isEmpty()) {
        targets.add(Target.left(left.key(), null));
      }
      left.rootIds().forEach(rootId -> targets.add(Target.left(left.key(), rootId)));
    }
    return targets;
  }

  private List<Target> closedNow(Closes closes) {
    var addressed = closes.statuses().stream().filter(AddressedThreads::isAddressed).toList();
    if (addressed.isEmpty()) {
      return List.of();
    }
    var previous = closes.previousFindings();
    var roots =
        followUpAnalyzer.matchFindingThreads(
            previous, closes.inlineComments().comments(), botIdentity);
    var targets = new ArrayList<Target>();
    for (var status : addressed) {
      if (status.fromEarlierRound()) {
        // An earlier round's status names no finding by id: it has only the thread the backstop
        // located by the finding's marker and own content, when it carries one (#958).
        var earlier = status.earlierRound();
        addTarget(targets, status, earlier.finding(), earlier.threadRootId(), closes);
      } else if (status.id() >= 1 && status.id() <= previous.size()) {
        addTarget(targets, status, previous.get(status.id() - 1), roots.get(status.id()), closes);
      }
    }
    return targets;
  }

  private void addTarget(
      List<Target> targets,
      ReviewResult.PreviousFindingStatus status,
      ReviewResponse.Finding finding,
      Long rootId,
      Closes closes) {
    if (!isSupersededWithoutDiff(status, finding, closes.withoutDiff())) {
      targets.add(target(status, finding, rootId));
    }
  }

  /**
   * Whether {@code status} closed its finding, which resolves its thread whichever round raised it:
   * a landed fix, a maintainer's decline or clear, or its code leaving the diff (#1066, #1761), but
   * for {@link #isSupersededWithoutDiff}.
   */
  private static boolean isAddressed(ReviewResult.PreviousFindingStatus status) {
    return FindingLedger.RESOLVED.equalsIgnoreCase(status.status())
        || FindingLedger.JUSTIFIED.equalsIgnoreCase(status.status())
        || FindingLedger.SUPERSEDED.equalsIgnoreCase(status.status());
  }

  /**
   * Whether {@code finding} was closed because its code is not in the diff, on a file that has
   * none. Its thread stays open, for a reader to see to.
   */
  private static boolean isSupersededWithoutDiff(
      ReviewResult.PreviousFindingStatus status,
      ReviewResponse.Finding finding,
      Set<String> withoutDiff) {
    return FindingLedger.SUPERSEDED.equalsIgnoreCase(status.status())
        && finding.file() != null
        && withoutDiff.contains(finding.file());
  }

  /**
   * The thread of {@code finding}. It gets the clear's reply only under the exact note {@link
   * FollowUpAnalyzer#conversationClearedNote} writes, whose only producer is that directive.
   */
  private Target target(
      ReviewResult.PreviousFindingStatus status, ReviewResponse.Finding finding, Long rootId) {
    return new Target(
        FindingLedger.Subject.of(finding).key(),
        rootId,
        FollowUpAnalyzer.conversationClearedNote(botIdentity).equals(status.note()),
        "%s:%d (%s)"
            .formatted(
                LogSafe.oneLine(finding.file()), finding.line(), LogSafe.oneLine(status.status())));
  }
}
