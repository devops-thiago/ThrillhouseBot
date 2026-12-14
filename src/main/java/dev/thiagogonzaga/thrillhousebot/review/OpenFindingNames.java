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
import dev.thiagogonzaga.thrillhousebot.github.GitHubUrls;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Names the previous findings a review body counts as still open (#1436), one row per entry of
 * {@link ReviewResult#openPreviousFindings()}, the set {@link
 * ReviewResult#unresolvedPreviousCount()} counts.
 *
 * <p>A row is the {@code path:line} and title {@link ClosedFindingNames} prints, which is what an
 * {@code @thrillhousebot resolved} comment names a finding by, followed by a link to the finding's
 * review thread or a mark saying why there is none. Unlike the closed list there is no cap on the
 * number of names: only GitHub's body length limit cuts the list, and the cut says how many rows it
 * left out. The most severe findings come first, so a cut drops the least severe.
 *
 * <p>Every open item a review or the summary lists either links its thread or comes with {@link
 * #clearingInstruction}, the comment that clears an item with no thread (#548). The section ends
 * with it when one of its rows has no thread, inside the markers, so a later round drops it with
 * the rows.
 */
final class OpenFindingNames {

  /**
   * Opening words of the section, under {@code botName}. {@code
   * FollowUpAnalyzer.withoutClosedFindingNames} removes the section by the {@link
   * ReadBackMarkers#PREVIOUS_START} line above them, so a later round never reads these rows back
   * as new findings (#455).
   */
  static String reviewBodyLeadIn(String botName) {
    return botName + " still lists ";
  }

  /**
   * {@link #reviewBodyLeadIn} under the product's name, as builds before the configured name wrote
   * it: {@code FollowUpAnalyzer} still recognizes a section by it, so it stays word for word.
   */
  static final String REVIEW_BODY_LEAD_IN = "ThrillhouseBot still lists ";

  static final String DOUBLE_CHECK_MARK = " _(double-check item, no thread)_";

  static final String NO_THREAD_MARK = " _(no review thread found)_";

  /**
   * What a row says when the finding's thread was looked for and not found among inline comments
   * that were not all read ({@link InlineComments}): whether it has one is not known, so the row
   * does not say it has none. The sentence on clearing an item that has no thread is still given:
   * it is conditional, and the reader has nowhere else to learn it.
   */
  static final String THREADS_UNREAD_MARK = " _(review threads could not all be read)_";

  static final String NEW_THREAD_MARK = " _(thread posted with this review)_";

  private static final String CLEARING_OPENING =
      "To clear an item that has no review thread, comment `@";

  private static final String CLEARING_MIDDLE =
      " resolved <path>:<line> — <title>` on this pull request once it is fixed, or `@";

  private static final String CLEARING_CLOSING =
      " declined <path>:<line> — <title>` with the reason on the next line, using the item's own"
          + " path, line and title. Both need write access to the repository.";

  /** Room kept for the line saying how many rows were left out. */
  private static final int REMAINDER_RESERVE = 100;

  private static final int END_LENGTH = ReadBackMarkers.PREVIOUS_END.length();

  private OpenFindingNames() {}

  /**
   * What the rows are linked from.
   *
   * @param inlineComments the pull request's inline comments as the round read them, and whether
   *     that read is complete
   * @param postedNow the findings this review opened a thread for, which {@code inlineComments}
   *     predates
   * @param raisedNow the findings this review raised. One of them that is not in {@code postedNow}
   *     got no thread from this review, and that is known whatever was read of the inline comments
   * @param pullRequestUrl the pull request's page, which a thread anchor is appended to
   */
  record Threads(
      InlineComments inlineComments,
      List<Finding> postedNow,
      List<Finding> raisedNow,
      BotIdentity botIdentity,
      String pullRequestUrl) {

    /** The threads of the pull request {@code owner}/{@code repo}#{@code prNumber}. */
    static Threads of(
        InlineComments inlineComments,
        List<Finding> postedNow,
        List<Finding> raisedNow,
        BotIdentity botIdentity,
        String owner,
        String repo,
        int prNumber) {
      return new Threads(
          inlineComments,
          postedNow,
          raisedNow,
          botIdentity,
          GitHubUrls.pullRequest(owner, repo, prNumber));
    }
  }

  /**
   * How to clear or decline an open item that has no review thread: the two comments {@code
   * FollowUpAnalyzer} acts on from the pull request conversation, under the name the install
   * answers to. The directives are in code spans, which that reader does not take for directives in
   * use. It speaks of the item, not of a row, since it also serves the rows a length cut left out.
   */
  static String clearingInstruction(BotIdentity botIdentity) {
    return clearingInstruction(botIdentity.primaryMention());
  }

  private static String clearingInstruction(String mention) {
    return CLEARING_OPENING + mention + CLEARING_MIDDLE + mention + CLEARING_CLOSING;
  }

  /**
   * Whether {@code line} is {@link #clearingInstruction} under some one-word name, the whole of it
   * and nothing more, since the line is dropped from what a later round reads of a review body
   * (#455).
   */
  static boolean isClearingInstruction(String line) {
    if (!line.startsWith(CLEARING_OPENING)) {
      return false;
    }
    var nameEnd = line.indexOf(' ', CLEARING_OPENING.length());
    return nameEnd > CLEARING_OPENING.length()
        && line.equals(clearingInstruction(line.substring(CLEARING_OPENING.length(), nameEnd)));
  }

  /**
   * The section listing {@code open}, at most {@code maxLength} characters when that leaves room
   * for its first line, or an empty string when nothing is open. It ends with {@link
   * #clearingInstruction} when a row has no thread, listed or left out by the length cut, and the
   * whole instruction fits. A row whose thread could not be told counts as one with no thread link.
   */
  static String section(List<Finding> open, Threads threads, int maxLength) {
    return section(open, threads, maxLength, true);
  }

  /**
   * {@link #section} for a body that has already given {@link #clearingInstruction} or its like
   * above the rows, so the section does not repeat it.
   */
  static String sectionUnderInstruction(List<Finding> open, Threads threads, int maxLength) {
    return section(open, threads, maxLength, false);
  }

  private static String section(
      List<Finding> open, Threads threads, int maxLength, boolean instruct) {
    if (open.isEmpty()) {
      return "";
    }
    var leadIn =
        ReadBackMarkers.PREVIOUS_START
            + "\n"
            + reviewBodyLeadIn(BrandChrome.proseName(threads.botIdentity()))
            + open.size()
            + " previous finding(s) as open:\n\n";
    var references =
        open.stream()
            .sorted(Comparator.comparing(Finding::risk))
            .map(finding -> Map.entry(finding, threadReference(finding, threads)))
            .toList();
    var rows = references.stream().map(row -> row(row.getKey(), row.getValue())).toList();
    var threadless = references.stream().anyMatch(row -> !pointsAtAThread(row.getValue()));
    var instruction =
        instruct && threadless ? "\n" + clearingInstruction(threads.botIdentity()) + "\n" : "";
    var all = leadIn + String.join("", rows) + instruction + ReadBackMarkers.PREVIOUS_END;
    if (all.length() <= maxLength) {
      return all;
    }
    // The instruction goes in whole or not at all: a body cut inside it would keep a fragment
    // that a later round no longer recognises. Where it fits, rows give way to it.
    var fits = leadIn.length() + REMAINDER_RESERVE + instruction.length() <= maxLength - END_LENGTH;
    var bare = leadIn + String.join("", rows) + ReadBackMarkers.PREVIOUS_END;
    if (!fits && bare.length() <= maxLength) {
      return bare;
    }
    var closing = (fits ? instruction : "") + ReadBackMarkers.PREVIOUS_END;
    var reserve = REMAINDER_RESERVE + closing.length();
    var sb = new StringBuilder(leadIn);
    var listed = 0;
    while (sb.length() + rows.get(listed).length() + reserve <= maxLength) {
      sb.append(rows.get(listed));
      listed++;
    }
    return sb.append("- …and ")
        .append(rows.size() - listed)
        .append(" more that do not fit within GitHub's comment length limit\n")
        .append(closing)
        .toString();
  }

  private static String row(Finding finding, String reference) {
    return "- "
        + ClosedFindingNames.describe(finding.file(), finding.line(), finding.title())
        + reference
        + "\n";
  }

  /**
   * Whether {@code reference}, as {@link #threadReference} gives it, points at a thread. A row
   * whose thread could not be told ({@link #THREADS_UNREAD_MARK}) does not, like one known to have
   * none: either way nothing on the row says where to reply.
   */
  static boolean pointsAtAThread(String reference) {
    return !reference.equals(NO_THREAD_MARK)
        && !reference.equals(DOUBLE_CHECK_MARK)
        && !reference.equals(THREADS_UNREAD_MARK);
  }

  /**
   * Where the thread of {@code finding} is, or the mark saying why there is none. A thread that was
   * not found is said to be missing only when the inline comments were all read; otherwise the mark
   * says they were not ({@link #THREADS_UNREAD_MARK}), whatever the finding is rated for, since a
   * double-check item can have had a thread posted for it in a later round. A finding this review
   * raised is the exception: it has the thread this review opened for it or none, and that is known
   * whatever was read.
   */
  static String threadReference(Finding finding, Threads threads) {
    var root =
        FollowUpAnalyzer.openFindingThread(
            finding, threads.inlineComments().comments(), threads.botIdentity());
    if (root.isPresent()) {
      return " ([thread](" + threads.pullRequestUrl() + "#discussion_r" + root.get() + "))";
    }
    if (threads.postedNow().stream()
        .anyMatch(posted -> PrSummaryGenerator.reRaises(posted, finding))) {
      return NEW_THREAD_MARK;
    }
    var raisedNow =
        threads.raisedNow().stream()
            .anyMatch(raised -> PrSummaryGenerator.reRaises(raised, finding));
    if (!raisedNow && !threads.inlineComments().complete()) {
      return THREADS_UNREAD_MARK;
    }
    return finding.postsInline() ? NO_THREAD_MARK : DOUBLE_CHECK_MARK;
  }
}
