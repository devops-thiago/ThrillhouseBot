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
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Works out a pull request's finding rows after a review round (#1319), without touching the
 * database: the rows the round adds or changes, and whether any previous finding's status moved.
 *
 * <p>Each row is one finding, keyed by the key its thread marker carries ({@link
 * SuggestionFormatter#findingKey}): the same file, line and title in a later round is the same
 * finding, so a re-raise updates its row instead of adding one, an open one too: what the round
 * raised, and the round itself. A round's own findings get a row each, open, with the side of the
 * diff its quote was on, whether the quote was there in that round and the file's blob SHA at the
 * round's head. The round's statuses on previous findings update those findings' rows; a status is
 * written only when it differs from the stored one. A previous finding with no row yet (a pull
 * request reviewed before the table existed) gets one from the round, with nothing known about how
 * it was anchored, so the checks fall back to what they did before.
 *
 * <p>What a round leaves out is completed by {@link LeftOutRows}.
 */
final class FindingLedger {

  static final String OPEN = "open";
  static final String RESOLVED = "resolved";
  static final String JUSTIFIED = "justified";
  static final String SUPERSEDED = "superseded";

  /**
   * A "Things to double-check" item this round raised again as a finding of its own, which carries
   * it from then on (#969, #1312). That finding usually comes back under another key, so this
   * item's row would otherwise stay open beside the replacement's until the pull request closed.
   */
  static final String REPLACED = "replaced";

  private static final Set<String> CLOSED = Set.of(RESOLVED, JUSTIFIED, SUPERSEDED);

  private FindingLedger() {}

  /**
   * What a finding row says about its finding.
   *
   * @param file the file, as the diff spells it
   * @param line the head-side line the marker key was computed over
   * @param quote the code the finding quotes ({@code suggestion_old}); {@code null} when none
   */
  record Subject(
      String file, int line, String risk, String confidence, String title, String quote) {

    static Subject of(ReviewResponse.Finding finding) {
      return new Subject(
          finding.file(),
          finding.line(),
          finding.risk(),
          finding.confidence(),
          finding.title(),
          finding.suggestionOld());
    }

    static Subject of(Finding finding) {
      return new Subject(
          finding.file(),
          finding.line(),
          finding.risk() == null ? null : finding.risk().name().toLowerCase(Locale.ROOT),
          finding.confidence().name().toLowerCase(Locale.ROOT),
          finding.title(),
          finding.suggestionOld());
    }

    String key() {
      return SuggestionFormatter.findingKey(file, line, title);
    }

    /** This finding at another rating. */
    Subject rated(String risk, String confidence) {
      return new Subject(file, line, risk, confidence, title, quote);
    }

    /** The finding as far as a row keeps it: no description, and no suggested replacement. */
    ReviewResponse.Finding asFinding() {
      return ReviewResponse.Finding.builder()
          .risk(risk)
          .confidence(confidence)
          .file(file)
          .line(line)
          .title(title)
          .suggestionOld(quote)
          .build();
    }
  }

  /**
   * A finding's status and where it was set.
   *
   * @param value {@link #OPEN}, {@link #RESOLVED}, {@link #JUSTIFIED}, {@link #SUPERSEDED} or
   *     {@link #REPLACED}
   * @param raisedHead the head of the round that last raised the finding; {@code null} when not
   *     known
   * @param changedHead the head of the round that last changed the status; {@code null} on a closed
   *     finding while one half of its close is left for the next round ({@link #unfinished}), and
   *     on an open one the round {@code round} listed or opened again and did not raise
   * @param round the review session that last set the status or raised the finding again, by the id
   *     the rounds are ordered by; {@code null} on a row written before it was kept. The heads give
   *     no order: one is reviewed more than once ({@link StoredRounds}). A round that opens a
   *     closed finding again without raising it leaves the one that closed it
   */
  record Status(String value, String raisedHead, String changedHead, Long round) {

    /**
     * Whether the finding is closed with one half still to do (#1437): a maintainer's reply closed
     * it and no round has recorded that yet, or a round closed it and could not resolve its thread.
     */
    boolean unfinished() {
      return changedHead == null && !OPEN.equals(value);
    }

    /**
     * Whether the round that set the open finding's row only listed it, and an earlier one raised
     * it on {@link #raisedHead}.
     */
    boolean onlyListed() {
      return OPEN.equals(value) && round != null && changedHead == null && raisedHead != null;
    }

    /**
     * Whether the row is closed by the round it names, so the finding was raised before that one.
     */
    boolean closedByRound() {
      return !OPEN.equals(value) && round != null && !unfinished();
    }
  }

  /**
   * The finding's inline thread.
   *
   * @param id the thread's root comment id; {@code null} while the finding has no thread (a "Things
   *     to double-check" item, or a comment GitHub refused)
   * @param head the commit the thread was posted on, the head of the round that posted it
   */
  record Thread(Long id, String head) {
    static final Thread NONE = new Thread(null, null);
  }

  /**
   * One finding's row.
   *
   * @param anchor how the finding was anchored in the round that raised it; {@code null} when not
   *     known
   * @param blobSha the blob SHA of its file at the head of the round that raised it; {@code null}
   *     when not known
   */
  record Row(
      String key,
      Subject subject,
      DiffLineResolver.RaisedAnchor anchor,
      String blobSha,
      Status status,
      Thread thread) {

    /**
     * Whether the next review may need this row to know its finding ({@link
     * StoredRounds#leaveToRow}). A finding whose code left the diff or that another replaced is
     * over, whoever knows it.
     */
    boolean mayBeUnread() {
      return !SUPERSEDED.equals(status.value()) && !REPLACED.equals(status.value());
    }

    /** This row with the status {@code round} gives it, set at {@code head}. */
    Row withStatus(String value, String head, Long round) {
      return new Row(
          key,
          subject,
          anchor,
          blobSha,
          new Status(value, status.raisedHead(), head, round),
          thread);
    }

    /** This closed row with one half of its close left to do ({@link Status#unfinished}). */
    Row unfinished(String value) {
      return withStatus(value, null, status.round());
    }

    /**
     * This row once a round raised its finding again as {@code again}: what that round raised, on
     * the thread this row knows. While the finding was open a lower rating does not replace a more
     * severe one, as the rounds list it ({@link FollowUpAnalyzer#listedAsEarlierCopy}).
     */
    Row raisedAgain(Row again) {
      var kept =
          OPEN.equals(status.value())
                  && RiskLevel.fromString(subject.risk())
                          .compareTo(RiskLevel.fromString(again.subject().risk()))
                      < 0
              ? again.subject().rated(subject.risk(), subject.confidence())
              : again.subject();
      return new Row(key, kept, again.anchor(), again.blobSha(), again.status(), thread);
    }

    Row withThread(Thread newThread) {
      return new Row(key, subject, anchor, blobSha, status, newThread);
    }
  }

  /**
   * What a round tells the ledger.
   *
   * @param id the review session the round runs as; {@code null} when not known
   * @param head the head commit the round reviewed
   * @param raised the round's own findings, as posted
   * @param statuses each previous finding's status this round, by key ({@link #statuses})
   * @param blobs each changed file's blob SHA at {@code head}
   * @param lineResolver the round's diff, for the side and presence of each new finding's quote
   * @param threads each finding's thread found on the pull request, by key ({@link #threads})
   */
  record Round(
      Long id,
      String head,
      List<Finding> raised,
      Map<String, Reported> statuses,
      Map<String, String> blobs,
      DiffLineResolver lineResolver,
      Map<String, Thread> threads) {}

  /** A previous finding and the status a round gave it. */
  record Reported(Subject subject, String status) {}

  /**
   * The rows a round adds or changes.
   *
   * @param rows the new and changed rows, by key
   * @param statusMoved whether a previous finding's status differs from its stored one, a finding
   *     the round gave a status had no row to compare with, or the round is the first to record
   *     what a maintainer's reply closed
   * @param threads the threads of findings closed before this round that may still be open ({@link
   *     LeftOutRows})
   */
  record Update(Map<String, Row> rows, boolean statusMoved, List<AddressedThreads.Left> threads) {

    Update(Map<String, Row> rows, boolean statusMoved) {
      this(rows, statusMoved, List.of());
    }

    /**
     * This update once the round tried the closed findings' threads: a finding it closed whose
     * thread it could not resolve, one of {@code unresolved}, is left unfinished ({@link
     * Status#unfinished}), so the next round tries the thread again.
     */
    Update afterThreads(Set<String> unresolved) {
      var tried = new LinkedHashMap<>(rows);
      for (var key : unresolved) {
        tried.computeIfPresent(
            key,
            (same, row) ->
                OPEN.equals(row.status().value()) ? row : row.unfinished(row.status().value()));
      }
      return new Update(tried, statusMoved, threads);
    }
  }

  /** The rows {@code round} adds to or changes in {@code stored}. */
  static Update afterRound(Map<String, Row> stored, Round round) {
    var changed = new LinkedHashMap<String, Row>();
    var moved = false;
    for (var entry : round.statuses().entrySet()) {
      var row = stored.get(entry.getKey());
      var status = entry.getValue().status();
      if (row == null) {
        moved = true;
        changed.put(
            entry.getKey(),
            new Row(
                entry.getKey(),
                entry.getValue().subject(),
                null,
                null,
                new Status(status, null, setAt(status, round), round.id()),
                Thread.NONE));
      } else if (!row.status().value().equals(status)) {
        moved = true;
        changed.put(
            entry.getKey(),
            row.withStatus(status, setAt(status, round), setBy(row.status(), status, round)));
      } else if (row.status().unfinished()) {
        // Only a reply's close is new to the pull request here, and that one is a resolved.
        moved |= RESOLVED.equals(status);
        changed.put(entry.getKey(), row.withStatus(status, round.head(), round.id()));
      } else if (row.status().round() == null && round.id() != null) {
        // Written before the round was kept: from here on a later close is known to be later.
        var head = OPEN.equals(status) ? null : row.status().changedHead();
        changed.put(entry.getKey(), row.withStatus(status, head, round.id()));
      }
    }
    for (var finding : round.raised()) {
      var subject = Subject.of(finding);
      var key = subject.key();
      var row = changed.getOrDefault(key, stored.get(key));
      var raised = raisedRow(key, subject, round);
      changed.put(key, row == null ? raised : row.raisedAgain(raised));
    }
    attachThreads(stored, changed, round.threads());
    return new Update(changed, moved);
  }

  /**
   * The head a status of a previous finding was set at: none for an open one, which the round lists
   * and does not raise ({@link Status#changedHead}).
   */
  private static String setAt(String status, Round round) {
    return OPEN.equals(status) ? null : round.head();
  }

  /**
   * The review the row names once {@code round} moved it from {@code before} to {@code status}. A
   * finding opened again and not raised keeps the one whose close is undone, which still says what
   * the raise came before.
   */
  private static Long setBy(Status before, String status, Round round) {
    return OPEN.equals(status) && before.closedByRound() ? before.round() : round.id();
  }

  private static Row raisedRow(String key, Subject subject, Round round) {
    return new Row(
        key,
        subject,
        raisedAnchor(subject, round.lineResolver()),
        subject.file() == null ? null : round.blobs().get(subject.file()),
        new Status(OPEN, round.head(), round.head(), round.id()),
        Thread.NONE);
  }

  /** Gives a row with no thread yet the thread found for its key. */
  private static void attachThreads(
      Map<String, Row> stored, Map<String, Row> changed, Map<String, Thread> threads) {
    for (var thread : threads.entrySet()) {
      var row = changed.getOrDefault(thread.getKey(), stored.get(thread.getKey()));
      if (row != null && row.thread().id() == null) {
        changed.put(thread.getKey(), row.withThread(thread.getValue()));
      }
    }
  }

  /**
   * The side of the diff a new finding's quote is on and whether it is there: the base side when
   * the quote is nowhere on the head side but among the lines the pull request removes, as the
   * publisher posts it (#1321).
   */
  static DiffLineResolver.RaisedAnchor raisedAnchor(
      Subject subject, DiffLineResolver lineResolver) {
    var quote = subject.quote();
    var side = DiffLineResolver.Side.RIGHT;
    if (quote != null
        && !quote.isBlank()
        && lineResolver.locateQuote(subject.file(), quote, subject.line()).isEmpty()
        && lineResolver.locateRemovedQuote(subject.file(), quote, subject.line()).isPresent()) {
      side = DiffLineResolver.Side.LEFT;
    }
    return new DiffLineResolver.RaisedAnchor(
        side, subject.file() != null && lineResolver.isFindingPresent(subject.file(), quote, side));
  }

  /**
   * Each previous finding's status this round, by key: the effective previous round's findings by
   * their id in {@code previous}, an earlier round's by the copies its status accounts for. A
   * status that closes a finding wins over one that holds another copy of it open.
   */
  static Map<String, Reported> statuses(
      List<ReviewResult.PreviousFindingStatus> statuses, List<ReviewResponse.Finding> previous) {
    var byKey = new LinkedHashMap<String, Reported>();
    for (var status : statuses) {
      var value = rowStatus(status.status(), status.note());
      if (value.isEmpty()) {
        continue;
      }
      if (status.fromEarlierRound()) {
        put(byKey, status.earlierRound().finding(), value.get());
      } else if (status.id() >= 1 && status.id() <= previous.size()) {
        put(byKey, previous.get(status.id() - 1), value.get());
      }
    }
    return byKey;
  }

  /**
   * {@code statuses} under the keys {@code stored} holds their findings by. A row whose title or
   * file was cut to its column is held by the key of the whole text, which the finding read back
   * from the row no longer has.
   */
  static Map<String, Reported> underStoredKeys(
      Map<String, Row> stored, Map<String, Reported> statuses) {
    var cut = new HashMap<String, String>();
    for (var row : stored.values()) {
      cut.put(row.subject().key(), row.key());
    }
    var byKey = new LinkedHashMap<String, Reported>();
    statuses.forEach((key, reported) -> byKey.put(cut.getOrDefault(key, key), reported));
    return byKey;
  }

  /**
   * The keys of the open findings among {@code rows}: each row's own, and the one its finding read
   * back from it has, which differs once its title or file was cut to its column.
   */
  static Set<String> openKeys(Collection<Row> rows) {
    return keysIn(OPEN, rows);
  }

  /** The keys of the findings a maintainer declined among {@code rows}, as {@link #openKeys}. */
  static Set<String> declinedKeys(Collection<Row> rows) {
    return keysIn(JUSTIFIED, rows);
  }

  private static Set<String> keysIn(String status, Collection<Row> rows) {
    return rows.stream()
        .filter(row -> status.equals(row.status().value()))
        .flatMap(row -> Stream.of(row.key(), row.subject().key()))
        .collect(Collectors.toUnmodifiableSet());
  }

  private static void put(
      Map<String, Reported> byKey, ReviewResponse.Finding finding, String status) {
    var subject = Subject.of(finding);
    var key = subject.key();
    var current = byKey.get(key);
    if (current == null || OPEN.equals(current.status())) {
      byKey.put(key, new Reported(subject, status));
    }
  }

  /**
   * As {@link #rowStatus(String)}, except that an item held open as replaced by this round's own
   * finding ({@link FollowUpAnalyzer#REPLACED_NOTE}) is {@link #REPLACED}: its replacement's row is
   * the open one (#1312).
   */
  static Optional<String> rowStatus(String status, String note) {
    var value = rowStatus(status);
    return value.isPresent()
            && OPEN.equals(value.get())
            && FollowUpAnalyzer.REPLACED_NOTE.equals(note)
        ? Optional.of(REPLACED)
        : value;
  }

  /** The row status a round's status sets, or empty for one the ledger does not know. */
  static Optional<String> rowStatus(String status) {
    if (status == null) {
      return Optional.empty();
    }
    var value = status.toLowerCase(Locale.ROOT);
    if ("unresolved".equals(value)) {
      return Optional.of(OPEN);
    }
    return CLOSED.contains(value) ? Optional.of(value) : Optional.empty();
  }

  /**
   * The bot's own threads on the pull request, by the key their marker carries: the oldest thread
   * for a key, at the commit it was posted on, or at {@code head} when GitHub gives none.
   */
  static Map<String, Thread> threads(
      List<GitHubReviewClient.PullRequestComment> comments, BotIdentity bot, String head) {
    var byKey = new HashMap<String, Thread>();
    markedRoots(comments, bot)
        .forEach(
            (key, roots) ->
                roots.stream()
                    .min(Comparator.comparingLong(GitHubReviewClient.PullRequestComment::id))
                    .ifPresent(
                        first ->
                            byKey.put(
                                key,
                                new Thread(
                                    first.id(),
                                    first.originalCommitId() == null
                                        ? head
                                        : first.originalCommitId()))));
    return byKey;
  }

  /** The root comments of the bot's own finding threads, by the key their marker carries. */
  static Map<String, List<GitHubReviewClient.PullRequestComment>> markedRoots(
      List<GitHubReviewClient.PullRequestComment> comments, BotIdentity bot) {
    var byKey = new HashMap<String, List<GitHubReviewClient.PullRequestComment>>();
    for (var comment : comments) {
      if (comment.inReplyToId() != null
          || comment.user() == null
          || !bot.matches(comment.user().login())) {
        continue;
      }
      SuggestionFormatter.parseFindingKey(comment.body())
          .ifPresent(key -> byKey.computeIfAbsent(key, k -> new ArrayList<>()).add(comment));
    }
    return byKey;
  }
}
