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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongFunction;
import java.util.stream.IntStream;

/**
 * What the stored rounds say of the finding of an open row (#1437): whether they still count it,
 * and whether one of them closed it and could not write the row.
 *
 * <p>A stored round whose response cannot be read counts as one that was not stored: it says
 * neither what it raised nor what it closed.
 *
 * <p>The two are told apart by a recorded fact, the round that last set the row ({@link
 * FindingLedger.Status#round}), never by a commit: one head is reviewed more than once. Only a
 * round that ran after that one can have closed the finding the row holds open. Where the round is
 * not known, on a row written before it was kept or a history whose ids could not be read, nothing
 * shows that a close came later and the finding is read as open: counting one once more is safe,
 * dropping a present one is not.
 */
final class StoredRounds {

  /**
   * A finding's newest copy, or the close after it, and the position of its round, newest first.
   */
  private record At<T>(T value, int position) {}

  private final List<ReviewResponse> rounds = new ArrayList<>();
  private final List<String> heads = new ArrayList<>();
  private final List<Long> ids = new ArrayList<>();
  private final List<Instant> starts = new ArrayList<>();
  private final FollowUpAnalyzer.PostedThreads posted;
  private final Map<String, At<ReviewResponse.Finding>> copies = new HashMap<>();
  private final Map<String, At<String>> closes = new HashMap<>();

  /**
   * @param prior the prior rounds, newest first; one that only hands on unrecorded findings ({@link
   *     UnrecordedFindings}) is no stored round and is passed over, as is one that cannot be read
   * @param comments the pull request's review comments, for whether a finding has its thread
   */
  StoredRounds(
      PriorRounds prior, List<GitHubReviewClient.PullRequestComment> comments, BotIdentity bot) {
    this.posted = new FollowUpAnalyzer.PostedThreads(comments, bot);
    for (var i = 0; i < prior.responses().size(); i++) {
      var response = prior.responses().get(i);
      if (response.unrecordedFindings().isEmpty()
          && FollowUpAnalyzer.isPersistedResponse(response)) {
        rounds.add(response);
        heads.add(prior.of(prior.heads(), i));
        ids.add(prior.of(prior.ids(), i));
        starts.add(prior.of(prior.starts(), i));
      }
    }
    replay();
  }

  private void replay() {
    var reported = List.<ReviewResponse.Finding>of();
    for (var position = rounds.size() - 1; position >= 0; position--) {
      var round = rounds.get(position);
      closeReported(reported, round.previousFindingsStatus(), position);
      for (var finding : round.closedEarlierRound()) {
        // The round records that it closed the finding, not whether as resolved or superseded.
        close(finding, FindingLedger.RESOLVED, position);
      }
      if (!round.findings().isEmpty()) {
        reported = round.findings();
        for (var finding : reported) {
          var key = keyOf(finding);
          closes.remove(key);
          copies.put(key, new At<>(finding, position));
        }
      }
    }
  }

  private void closeReported(
      List<ReviewResponse.Finding> reported,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      int position) {
    for (var status : statuses) {
      if (status.id() >= 1
          && status.id() <= reported.size()
          && FollowUpAnalyzer.closesStoredFinding(status)) {
        FindingLedger.rowStatus(status.status())
            .ifPresent(value -> close(reported.get(status.id() - 1), value, position));
      }
    }
  }

  private void close(ReviewResponse.Finding finding, String status, int position) {
    closes.put(keyOf(finding), new At<>(status, position));
  }

  private static String keyOf(ReviewResponse.Finding finding) {
    return FindingLedger.Subject.of(finding).key();
  }

  /**
   * Whether the stored rounds still count {@code row}'s finding: one raised it, none closed it
   * since, and no later one raised a finding that replaced it.
   */
  boolean count(FindingLedger.Row row) {
    var copy = copies.get(row.key());
    return copy != null
        && !closes.containsKey(row.key())
        && !isReplaced(copy.value(), rounds.subList(0, copy.position()));
  }

  /**
   * The status a stored round gave the open {@code row}'s finding and could not write: its close,
   * or {@link FindingLedger#REPLACED} for a double-check item, by a round that ran after the one
   * that last set the row. Empty while the rounds still count the finding.
   *
   * <p>A round replaced an item only when it knew the item was open, which a stored round shows by
   * a copy it left open. An item only its row knows may have been missing from a later round that
   * raised the same defect, so nothing says that round carried it: listing both is safe.
   */
  Optional<String> unwritten(FindingLedger.Row row) {
    var setBy = row.status().round();
    if (setBy == null || count(row)) {
      return Optional.empty();
    }
    var after = after(setBy);
    var close = closes.get(row.key());
    if (close != null) {
      return close.position() < after ? Optional.of(close.value()) : Optional.empty();
    }
    return copies.containsKey(row.key()) && isReplaced(finding(row), rounds.subList(0, after))
        ? Optional.of(FindingLedger.REPLACED)
        : Optional.empty();
  }

  /**
   * Whether only {@code row} knows its finding, so the next review is handed it ({@link
   * UnrecordedFindings}): an open one the rounds do not count and did not close without writing it,
   * one a maintainer {@link #declinedOnlyOn declined}, or one that {@link #awaitsReview awaits a
   * review}.
   */
  boolean leaveToRow(FindingLedger.Row row) {
    return switch (row.status().value()) {
      case FindingLedger.OPEN -> !isKnown(row) && unwritten(row).isEmpty();
      case FindingLedger.JUSTIFIED -> declinedOnlyOn(row);
      default -> awaitsReview(row);
    };
  }

  /**
   * Whether the stored rounds count the finding of the open {@code row}. One with no file is
   * counted only by the round after the one that raised it, so an older copy says nothing of it
   * once a round that was not stored raised it again.
   */
  private boolean isKnown(FindingLedger.Row row) {
    var raisedBy = row.status().round();
    return row.subject().file() == null && raisedBy != null ? ids.contains(raisedBy) : count(row);
  }

  /**
   * Whether a maintainer declined the finding of {@code row} and no stored round knows it. The
   * rounds read a decline of an older finding again each time and store no close for it, so without
   * the row the round after the one that read it would know neither the finding nor the answer. One
   * with no file has no thread to be declined on. A close whose order is not known is that of the
   * row, which is closed as well.
   */
  private boolean declinedOnlyOn(FindingLedger.Row row) {
    if (row.subject().file() == null) {
      return false;
    }
    return closes.containsKey(row.key())
        ? row.status().round() != null && !closedSince(row)
        : !copies.containsKey(row.key());
  }

  /**
   * Whether {@code row} is closed as resolved and no stored round can say so: the rounds do not
   * count its finding, since the one that raised it is not stored, none closed it at or after the
   * round that last set the row, and either a maintainer's reply closed it outside a round or the
   * round that did was not stored. The next review has to weigh the finding, or it knows neither it
   * nor the reply on its thread and may post it again. A stored round that closed a finding and
   * could not resolve its thread leaves its row unfinished too, and is told apart by its own close.
   */
  boolean awaitsReview(FindingLedger.Row row) {
    var status = row.status();
    return FindingLedger.RESOLVED.equals(status.value())
        && (status.unfinished() || (status.round() != null && !reached(status.round())))
        && row.subject().file() != null
        && !count(row)
        && !closedSince(row);
  }

  /**
   * The findings of open {@code rows} that a review raised again after the newest copy the stored
   * rounds have, and that was not stored itself, by key, with the start of that review. The rounds
   * go on with their older copy, so a comment on the conversation has to be read against this start
   * (#1897). A review whose start is gone reads as later than every comment. A row that names no
   * review says nothing.
   *
   * @param startOf when a review session started, by its id; {@code null} for one that is gone
   */
  Map<String, Instant> raisedAgain(
      Collection<FindingLedger.Row> rows, LongFunction<Instant> startOf) {
    var raised = new HashMap<String, Instant>();
    for (var row : rows) {
      if (isRaisedAgain(row)) {
        var start = startOf.apply(row.status().round());
        raised.put(row.key(), start == null ? Instant.MAX : start);
      }
    }
    return raised;
  }

  /**
   * Whether the review that last set the open {@code row} raised its finding, on the head it left
   * there as the last to raise it, and not only listed it: a review that finds no row for an open
   * finding, or a closed one, writes an open one too.
   */
  private boolean isRaisedAgain(FindingLedger.Row row) {
    var status = row.status();
    var setBy = status.round();
    var copy = copies.get(row.key());
    return copy != null
        && setBy != null
        && FindingLedger.OPEN.equals(status.value())
        && status.raisedHead() != null
        && status.raisedHead().equals(status.changedHead())
        && !ids.contains(setBy)
        && after(setBy) <= copy.position();
  }

  /** The review session of the round that closed {@code row}'s finding; {@code null} for none. */
  Long closedBy(FindingLedger.Row row) {
    var close = closes.get(row.key());
    return close == null ? null : ids.get(close.position());
  }

  /** Whether the round that last set {@code row}, or a later one, closed its finding. */
  private boolean closedSince(FindingLedger.Row row) {
    var closedBy = closedBy(row);
    var setBy = row.status().round();
    return closedBy != null && setBy != null && closedBy >= setBy;
  }

  /**
   * Whether the thread under {@code root} was open when a stored round closed {@code row}'s
   * finding: it was posted before that round started. One posted since is the finding raised again,
   * maybe by a round that stored nothing, and the old close says nothing about it. Without both
   * times nothing shows which it is, and a thread left open costs less than a live one resolved.
   */
  boolean openedBeforeClose(FindingLedger.Row row, GitHubReviewClient.PullRequestComment root) {
    var close = closes.get(row.key());
    var closedIn = close == null ? null : starts.get(close.position());
    return closedIn != null
        && ConversationComments.writtenAt(root.id(), root.createdAt())
            .filter(created -> created.isBefore(closedIn))
            .isPresent();
  }

  /**
   * Whether a round after the one that last set {@code row} held its approval because an earlier
   * finding may be missing, on a head other than {@code head}: the pull request was told, and was
   * pushed to since. A row whose round is not known takes any such hold.
   */
  boolean heldOnAnotherHead(FindingLedger.Row row, String head) {
    return holdsSince(row)
        .mapToObj(heads::get)
        .anyMatch(heldAt -> heldAt != null && !heldAt.equals(head));
  }

  /** The positions of the rounds that held their approval after the one that last set the row. */
  private IntStream holdsSince(FindingLedger.Row row) {
    var setBy = row.status().round();
    return IntStream.range(0, setBy == null ? rounds.size() : after(setBy))
        .filter(position -> rounds.get(position).heldForUnreadableRound());
  }

  /**
   * Whether a stored round has read {@code row} already, so an operator was told of its finding: a
   * round ran after the one that last set the row. That round is not known on a row with no file
   * from before it was kept, where a hold given since is the only sign.
   */
  boolean hasRead(FindingLedger.Row row) {
    var setBy = row.status().round();
    return setBy == null
        ? row.subject().file() == null && holdsSince(row).findAny().isPresent()
        : reached(setBy);
  }

  /** How many stored rounds ran after the round {@code id}; those are the first ones. */
  private int after(Long id) {
    var after = 0;
    while (after < ids.size() && ids.get(after) != null && ids.get(after) > id) {
      after++;
    }
    return after;
  }

  /** Whether the round {@code id} or a later one is stored. */
  boolean reached(Long id) {
    return id != null && (after(id) > 0 || ids.contains(id));
  }

  /**
   * {@code row}'s finding: the newest copy a round stored, which holds the text the row does not
   * keep, at the grade and quote the row has.
   */
  ReviewResponse.Finding finding(FindingLedger.Row row) {
    var copy = copies.get(row.key());
    var kept = row.subject().asFinding();
    return copy == null
        ? kept
        : copy.value().toBuilder()
            .risk(kept.risk())
            .confidence(kept.confidence())
            .suggestionOld(kept.suggestionOld())
            .build();
  }

  private boolean isReplaced(ReviewResponse.Finding finding, List<ReviewResponse> later) {
    return FollowUpAnalyzer.isReplacedIn(later, finding, posted);
  }
}
