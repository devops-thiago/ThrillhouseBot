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
   * Opening words of the section. {@code FollowUpAnalyzer.withoutClosedFindingNames} removes the
   * section by them, so a later round never reads these rows back as new findings (#455).
   */
  static final String REVIEW_BODY_LEAD_IN = "ThrillhouseBot still lists ";

  static final String DOUBLE_CHECK_MARK = " _(double-check item, no thread)_";

  static final String NO_THREAD_MARK = " _(no review thread found)_";

  static final String NEW_THREAD_MARK = " _(thread posted with this review)_";

  private static final String CLEARING_OPENING =
      "To clear an item that has no review thread, comment `@";

  private static final String CLEARING_CLOSING =
      " resolved <path>:<line> — <title>` on this pull request, with the path, line and title"
          + " shown for it. This needs write access to the repository.";

  /** Room kept for the line saying how many rows were left out. */
  private static final int REMAINDER_RESERVE = 100;

  private OpenFindingNames() {}

  /**
   * What the rows are linked from.
   *
   * @param inlineComments the pull request's inline comments as the round loaded them
   * @param postedNow the findings this review opened a thread for, which {@code inlineComments}
   *     predates
   * @param pullRequestUrl the pull request's page, which a thread anchor is appended to
   */
  record Threads(
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      List<Finding> postedNow,
      BotIdentity botIdentity,
      String pullRequestUrl) {}

  /**
   * How to clear an open item that has no review thread: the comment {@code
   * FollowUpAnalyzer.clearNamedInConversation} acts on, under the name the install answers to. The
   * directive is in a code span, which that reader does not take for a directive in use.
   */
  static String clearingInstruction(BotIdentity botIdentity) {
    return CLEARING_OPENING + botIdentity.primaryMention() + CLEARING_CLOSING;
  }

  /**
   * Whether {@code line} is {@link #clearingInstruction} under some name. Both ends are required
   * with one word between them, since the line is dropped from what a later round reads of a review
   * body (#455).
   */
  static boolean isClearingInstruction(String line) {
    var nameEnd = line.length() - CLEARING_CLOSING.length();
    return line.startsWith(CLEARING_OPENING)
        && line.endsWith(CLEARING_CLOSING)
        && nameEnd > CLEARING_OPENING.length()
        && line.substring(CLEARING_OPENING.length(), nameEnd).chars().noneMatch(c -> c == ' ');
  }

  /**
   * The section listing {@code open}, at most {@code maxLength} characters when that leaves room
   * for its first line, or an empty string when nothing is open. It ends with {@link
   * #clearingInstruction} when a row has no thread.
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
            + REVIEW_BODY_LEAD_IN
            + open.size()
            + " previous finding(s) as open:\n\n";
    var references =
        open.stream()
            .sorted(Comparator.comparing(Finding::risk))
            .map(finding -> Map.entry(finding, threadReference(finding, threads)))
            .toList();
    var rows = references.stream().map(row -> row(row.getKey(), row.getValue())).toList();
    var threadless = references.stream().anyMatch(row -> !hasThread(row.getValue()));
    var closing =
        (instruct && threadless ? "\n" + clearingInstruction(threads.botIdentity()) + "\n" : "")
            + ReadBackMarkers.PREVIOUS_END;
    var all = leadIn + String.join("", rows) + closing;
    if (all.length() <= maxLength) {
      return all;
    }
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

  /** Whether {@code reference}, as {@link #threadReference} gives it, points at a thread. */
  private static boolean hasThread(String reference) {
    return !reference.equals(NO_THREAD_MARK) && !reference.equals(DOUBLE_CHECK_MARK);
  }

  /** Where the thread of {@code finding} is, or the mark saying why there is none. */
  static String threadReference(Finding finding, Threads threads) {
    var root =
        FollowUpAnalyzer.openFindingThread(
            finding, threads.inlineComments(), threads.botIdentity());
    if (root.isPresent()) {
      return " ([thread](" + threads.pullRequestUrl() + "#discussion_r" + root.get() + "))";
    }
    if (threads.postedNow().stream()
        .anyMatch(posted -> PrSummaryGenerator.reRaises(posted, finding))) {
      return NEW_THREAD_MARK;
    }
    return finding.postsInline() ? NO_THREAD_MARK : DOUBLE_CHECK_MARK;
  }
}
