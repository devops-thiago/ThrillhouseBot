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
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSessionPersistence;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * What the earlier rounds of a pull request left for this one to read (#1437). {@link
 * ReviewContextLoader} builds the review's context from it; the class is apart from the loader to
 * keep that one under Sonar's dependency limit.
 *
 * @param rounds the stored rounds, behind the findings only a stored row holds
 * @param jsons the stored text of each of {@code rounds}
 * @param unrecorded the findings only a stored row holds
 * @param inlineComments the pull request's review comments; none without {@code hasContext}
 * @param hasContext whether anything is left from an earlier round
 * @param rowsRead whether the stored rows could be read
 * @param raisedAgain as {@link ReviewContextLoader.ReviewContext#raisedAgain}
 * @param raisedHeads as {@link ReviewContextLoader.ReviewContext#raisedHeads}
 * @param raisedBefore as {@link ReviewContextLoader.ReviewContext#raisedBefore}
 * @param firstClosedOn as {@link ReviewContextLoader.ReviewContext#firstClosedOn}
 * @param openBefore as {@link ReviewContextLoader.ReviewContext#openBefore}
 * @param declinedBefore as {@link ReviewContextLoader.ReviewContext#declinedBefore}
 */
record EarlierRounds(
    PriorRounds rounds,
    List<String> jsons,
    UnrecordedFindings unrecorded,
    InlineComments inlineComments,
    boolean hasContext,
    boolean rowsRead,
    Map<String, Instant> raisedAgain,
    Map<String, String> raisedHeads,
    Map<String, Instant> raisedBefore,
    Map<String, String> firstClosedOn,
    Set<String> openBefore,
    Set<String> declinedBefore) {

  /**
   * The category of every line this class logs: {@link ReviewContextLoader}'s, which these lines
   * belong to for an operator. Named by its text, since a reference back would make the two a
   * cycle; {@code ReviewContextLoaderTest} reads the lines there.
   */
  static final String LOG_CATEGORY = "dev.thiagogonzaga.thrillhousebot.review.ReviewContextLoader";

  /** Not the {@code Log} facade, which binds its category to the class holding the call. */
  private static final Logger log = Logger.getLogger(LOG_CATEGORY);

  /**
   * Reads the stored rounds, the stored rows and the review comments, and puts the findings only a
   * row holds before the rounds, as the newest.
   *
   * @param comments reads the pull request's review comments; not asked on a first review, which
   *     has no earlier finding whose thread could be looked for
   * @param sessionId the review session this round runs as
   */
  static EarlierRounds read(
      ReviewSessionPersistence sessions,
      FindingStates states,
      FollowUpAnalyzer analyzer,
      BotIdentity bot,
      Supplier<InlineComments> comments,
      ReviewOrchestrator.ReviewRequest req,
      long sessionId) {
    var scope = req.scope();
    var pr = req.prNumber();
    var storedJsons = sessions.findAllPriorAiResponseJsons(scope, pr, sessionId);
    // Each response is parsed once for the whole review: the context, the unresolved gate, the
    // approve backstop and the thread matching all reuse these objects. The heads, times and ids
    // come from the same history in the same order; the supersede guard needs the head of the round
    // this review reports on (#932).
    var stored =
        new PriorRounds(
            analyzer.parsePreviousResponses(storedJsons),
            sessions.findAllPriorCommitShas(scope, pr, sessionId),
            sessions.findAllPriorStartTimes(scope, pr, sessionId),
            sessions.findAllPriorEndTimes(scope, pr, sessionId),
            sessions.findAllPriorIds(scope, pr, sessionId));
    var rows = rowsToRead(states, req);
    var hasContext = !storedJsons.isEmpty() || rows.filter(read -> !read.isEmpty()).isPresent();
    var inlineComments = hasContext ? comments.get() : InlineComments.NONE;
    var known = rows.orElse(List.of());
    var storedRounds = new StoredRounds(stored, inlineComments.comments(), bot);
    var unrecorded =
        UnrecordedFindings.of(known, storedRounds, req.commitSha(), sessions::findStartTime);
    logUnrecorded(req, unrecorded);
    return new EarlierRounds(
        stored.behind(unrecorded),
        unrecorded.before(storedJsons, round -> analyzer.asStoredJson(round.asRaised())),
        unrecorded,
        inlineComments,
        hasContext,
        rows.isPresent(),
        storedRounds.raisedAgain(known, sessions::findStartTime),
        storedRounds.raisedHeads(known),
        storedRounds.raisedBefore(known, sessions::findStartTime),
        storedRounds.firstClosedOn(known),
        FindingLedger.openKeys(known),
        FindingLedger.declinedKeys(known));
  }

  /** The stored text of the round at {@code index}; {@code null} when no round is stored. */
  String storedJson(int index) {
    return hasStoredRound() ? jsons.get(index) : null;
  }

  private boolean hasStoredRound() {
    return jsons.size() > unrecorded.rounds().size();
  }

  /** {@code older}, some of the stored rounds, behind the findings only a row holds, as raised. */
  List<ReviewResponse> withUnrecorded(List<ReviewResponse> older) {
    return unrecorded.before(older, UnrecordedFindings.Round::asRaised);
  }

  /** As {@link ReviewContextLoader.ReviewContext#heldUntilPush}. */
  boolean heldUntilPush() {
    return !unrecorded.unplaced().isEmpty();
  }

  /**
   * As {@link ReviewContextLoader.ReviewContext#openFindingsUnread}.
   *
   * @param firstVisible whether the pull request shows no earlier review
   */
  boolean openFindingsUnread(boolean firstVisible) {
    var reviewedBefore = hasStoredRound() || !firstVisible;
    return (reviewedBefore && !rowsRead) || heldUntilPush();
  }

  /**
   * The pull request's stored rows whose finding the stored rounds may not know ({@link
   * FindingLedger.Row#mayBeUnread}), or empty when they could not be read: that is never taken for
   * none, so a review that finds nothing else then holds its approval.
   */
  private static Optional<List<FindingLedger.Row>> rowsToRead(
      FindingStates states, ReviewOrchestrator.ReviewRequest req) {
    try {
      return Optional.of(
          states.load(req.scope(), req.prNumber()).values().stream()
              .filter(FindingLedger.Row::mayBeUnread)
              .toList());
    } catch (RuntimeException e) {
      log.warnf(
          "Could not read the stored findings of %s/%s #%d; one no stored review round accounts for"
              + " may be missing from this review: %s",
          req.owner(), req.repo(), req.prNumber(), LogSafe.oneLine(e.toString()));
      return Optional.empty();
    }
  }

  /**
   * Names the findings a stored row alone knows: those counted from it, and those with no file the
   * approval is held for. Each is a warning until a stored round has read it ({@link
   * StoredRounds#hasRead}) and quiet after that, though a held approval always says why.
   */
  private static void logUnrecorded(
      ReviewOrchestrator.ReviewRequest req, UnrecordedFindings unrecorded) {
    var unplaced = unrecorded.unplaced();
    if (!unplaced.isEmpty()) {
      log.logf(
          Collections.disjoint(unplaced, unrecorded.news()) ? Logger.Level.INFO : Logger.Level.WARN,
          "Holding the approval of %s/%s #%d: no stored review round accounts for finding(s) that"
              + " have no file, so no review can check them; a push after a review held for them"
              + " ends the hold: finding key(s) %s",
          req.owner(),
          req.repo(),
          req.prNumber(),
          String.join(", ", unplaced));
    }
    var counted = unrecorded.keys();
    var news = counted.stream().filter(unrecorded.news()::contains).toList();
    if (!news.isEmpty()) {
      log.warnf(
          "Finding(s) of %s/%s #%d are stored and no stored review round accounts for them;"
              + " counting and checking them again: finding key(s) %s",
          req.owner(), req.repo(), req.prNumber(), String.join(", ", news));
    } else if (!counted.isEmpty()) {
      log.debugf(
          "Still counting finding(s) of %s/%s #%d from their stored rows alone: finding key(s) %s",
          req.owner(), req.repo(), req.prNumber(), String.join(", ", counted));
    }
  }
}
