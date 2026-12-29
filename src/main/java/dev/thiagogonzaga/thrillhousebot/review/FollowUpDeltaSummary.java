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

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Renders the opt-in "what moved since the last pass" section of a follow-up review outcome.
 *
 * <p>The section is separate from the persistent PR summary and carries no summary marker: that
 * marker would make {@code ReviewContextLoader} mistake it for the editable PR summary (#868). Its
 * counts come from the round's reconciled statuses, the same counts the summary's status table and
 * the check run read ({@link ReviewResult#resolvedPreviousCount}, {@link
 * ReviewResult#supersededPreviousCount}, {@link ReviewResult#justifiedPreviousCount} and {@link
 * ReviewResult#unresolvedPreviousCount}), with closed findings named by locator and title through
 * {@link ClosedFindingNames}. Declined and superseded statuses are not fixes; a superseded finding
 * is counted and named on its own line (#1318), and so is a justified one (#1410), in the round
 * that records the decline and not again, so resolved, superseded, justified and still open add up
 * to the findings carried in. An earlier-round close recorded on this round is counted and named
 * once (#1066).
 *
 * <p>A thread this round posted for a finding that was only a "Things to double-check" item before
 * is counted under still open, as the item it carries (#969), so the section names it on a line of
 * its own; a new finding that went only under "Things to double-check" is counted as new, and the
 * new count says how many of those have no thread (#1312). Neither changes a count. The new
 * findings are named under their count like the closed ones and those threads, so every count of
 * the section has its list: a round that posted four threads, three of them for earlier items, read
 * "New findings this round: 1" and named the new one nowhere (ThrillhouseBot-test#298). A finding
 * that replaces an earlier item and gets no thread (listed under "Things to double-check" again, or
 * past the comment cap) is counted the same way, as still open, and named on a line of its own
 * (#1831).
 *
 * <p>Only a finding the round raised or a closure earns a delta. Findings that merely stay open
 * never add a section on their own. A superseded finding refreshing the PR summary does not
 * suppress the section (#927); the publisher suppresses it on a successful explicit {@code
 * /summary} command. Coverage and verification disclosures stay with the counts, and the review
 * keeps its actual verdict and delivery fallback instead of making a separate delta write.
 */
final class FollowUpDeltaSummary {

  /**
   * Title passed to {@link BrandChrome#heading(int, String)} for the delta section. It keeps the
   * default name under a custom bot identity (#1663): {@link #isDeltaHeading} reads the heading
   * back by exact match, so it is a fixed form like the summary heading.
   */
  static final String DELTA_TITLE = "ThrillhouseBot — changes since the last review";

  /**
   * Plain Markdown heading of the delta section. Distinct from {@link
   * PrSummaryGenerator#SUMMARY_HEADING} on purpose — see the class javadoc.
   */
  static final String DELTA_HEADING = BrandChrome.PLAIN.heading(2, DELTA_TITLE);

  /** Mascot-branded heading of the delta section when {@link BrandChrome#iconEnabled()} is on. */
  static final String BRANDED_DELTA_HEADING = BrandChrome.DEFAULT.heading(2, DELTA_TITLE);

  private static final String NEW_COUNT = "- **New findings this round:** ";
  private static final String RESOLVED_COUNT = "- **Previous findings resolved:** ";
  private static final String SUPERSEDED_COUNT =
      "- **Previous findings superseded (targeted code left the diff):** ";
  private static final String JUSTIFIED_COUNT = "- **Previous findings justified:** ";
  private static final String OPEN_COUNT = "- **Previous findings still open:** ";
  private static final String PROMOTED_COUNT =
      "- **Earlier double-check items now posted as threads:** ";
  private static final String LISTED_AGAIN_COUNT =
      "- **Earlier double-check items raised again with no thread:** ";
  private static final String UNTHREADED_SUFFIX = " under Things to double-check)";

  /** A count, and on the new-findings line how many of them have no thread (#1312). */
  private static final Pattern COUNT =
      Pattern.compile("\\d{1,9}(?: \\(\\d{1,9}" + Pattern.quote(UNTHREADED_SUFFIX) + ")?");

  private static final String NAME_INDENT = "  ";

  private FollowUpDeltaSummary() {}

  /**
   * The delta section body, or {@link Optional#empty()} when this round has no delta to report.
   *
   * <p>"Delta" means the round moved something: it raised at least one finding, or it closed at
   * least one previous finding. A finding that replaces an earlier double-check item counts as
   * raised though it is not new (#1831): the review body lists it, and without the section that
   * body named neither the open count nor the findings still open (ThrillhouseBot-test#297).
   * Previous findings that merely stayed open are reported inside a section that renders for one of
   * those reasons, but never trigger one on their own — a pass that re-states the same open count
   * is exactly the per-push noise this feature must not add, and it is also the shape a miscounted
   * carry-over takes, which is better left un-amplified.
   */
  static Optional<String> render(
      ReviewResult result,
      List<ReviewResponse.Finding> previousFindings,
      Predicate<Finding> setToPost) {
    return render(result, previousFindings, setToPost, BrandChrome.PLAIN);
  }

  /**
   * Renders the delta section with {@code brand}'s heading chrome, or {@link Optional#empty()} when
   * this round has no delta to report.
   */
  static Optional<String> render(
      ReviewResult result,
      List<ReviewResponse.Finding> previousFindings,
      Predicate<Finding> setToPost,
      BrandChrome brand) {
    var resolved = result.resolvedPreviousCount();
    var superseded = result.supersededPreviousCount();
    var justified = result.justifiedPreviousCount();
    if (result.findings().isEmpty() && resolved == 0 && superseded == 0 && justified == 0) {
      return Optional.empty();
    }
    var newFindings = PrSummaryGenerator.newFindings(result);
    var replacing = replacements(result, previousFindings, setToPost);
    var heading = (brand == null ? BrandChrome.DEFAULT : brand).heading(2, DELTA_TITLE);
    var body =
        ReadBackMarkers.PREVIOUS_START
            + "\n"
            + heading
            + "\n\n"
            + NEW_COUNT
            + newFindings.size()
            + unthreadedClause(newFindings)
            + "\n"
            + ClosedFindingNames.bulletList(newFindings, NAME_INDENT)
            + RESOLVED_COUNT
            + resolved
            + "\n"
            + ClosedFindingNames.bulletList(
                result, previousFindings, NAME_INDENT, ClosedFindingNames.RESOLVED)
            + (superseded == 0
                ? ""
                : SUPERSEDED_COUNT
                    + superseded
                    + "\n"
                    + ClosedFindingNames.bulletList(
                        result, previousFindings, NAME_INDENT, ClosedFindingNames.SUPERSEDED))
            + (justified == 0
                ? ""
                : JUSTIFIED_COUNT
                    + justified
                    + "\n"
                    + ClosedFindingNames.bulletList(
                        result, previousFindings, NAME_INDENT, ClosedFindingNames.JUSTIFIED))
            + OPEN_COUNT
            + result.unresolvedPreviousCount()
            + "\n"
            + namedCount(PROMOTED_COUNT, replacing.threads())
            + namedCount(LISTED_AGAIN_COUNT, replacing.listed())
            + ReadBackMarkers.PREVIOUS_END;
    var coverageDisclosure =
        ReviewResult.truncationDisclosure(result.omittedFiles(), result.truncation());
    body +=
        // Counts cover the reviewed portion only. Preserve named gaps and clipped files (F8).
        coverageDisclosure;
    // The gap disclosure already includes verification; add its brief only without gaps (#623).
    if (result.truncation().verification().disclosed() && coverageDisclosure.isEmpty()) {
      body += "\n\n> ⚠️ " + ReviewResult.verificationBrief(result.truncation().verification());
    }
    return Optional.of(body);
  }

  /** Whether {@code line} is either the plain or mascot-branded delta section heading. */
  static boolean isDeltaHeading(String line) {
    if (line == null) {
      return false;
    }
    var trimmed = line.strip();
    return trimmed.equals(DELTA_HEADING) || trimmed.equals(BRANDED_DELTA_HEADING);
  }

  /** End of this producer's counts and closed-name section, never a following findings list. */
  static int endOfSection(List<String> lines, int start) {
    if (!isDeltaHeading(lines.get(start))) {
      return start;
    }
    var at = start + 1;
    while (at < lines.size() && lines.get(at).isBlank()) {
      at++;
    }
    if (at >= lines.size() || !hasCount(lines.get(at), NEW_COUNT)) {
      return start;
    }
    at = afterNames(lines, at + 1);
    if (at >= lines.size() || !hasCount(lines.get(at), RESOLVED_COUNT)) {
      return start;
    }
    at = afterOptionalCount(lines, afterNames(lines, at + 1), SUPERSEDED_COUNT);
    at = afterOptionalCount(lines, at, JUSTIFIED_COUNT);
    if (at >= lines.size() || !hasCount(lines.get(at), OPEN_COUNT)) {
      return start;
    }
    return afterOptionalCount(
        lines, afterOptionalCount(lines, at + 1, PROMOTED_COUNT), LISTED_AGAIN_COUNT);
  }

  /**
   * The line after the count under {@code prefix} at {@code at} and the findings named under it, or
   * {@code at} when that line is not such a count: the section prints a count of this kind only
   * when it is not zero.
   */
  private static int afterOptionalCount(List<String> lines, int at, String prefix) {
    return at < lines.size() && hasCount(lines.get(at), prefix) ? afterNames(lines, at + 1) : at;
  }

  /** The first line from {@code at} that is not a finding named under a count. */
  private static int afterNames(List<String> lines, int at) {
    var next = at;
    while (next < lines.size() && lines.get(next).startsWith(NAME_INDENT + "- ")) {
      next++;
    }
    return next;
  }

  private static boolean hasCount(String line, String prefix) {
    return line.startsWith(prefix) && COUNT.matcher(line.substring(prefix.length())).matches();
  }

  /** {@code " (N under Things to double-check)"} for the new findings with no thread, or "". */
  private static String unthreadedClause(List<Finding> newFindings) {
    var unthreaded = newFindings.stream().filter(f -> !f.postsInline()).count();
    return unthreaded == 0 ? "" : " (" + unthreaded + UNTHREADED_SUFFIX;
  }

  /**
   * The line counting {@code named} under {@code prefix} and the bullets naming them, or "" when
   * there are none.
   */
  private static String namedCount(String prefix, List<Finding> named) {
    return named.isEmpty()
        ? ""
        : prefix + named.size() + "\n" + ClosedFindingNames.bulletList(named, NAME_INDENT);
  }

  /**
   * This round's threads that carry an earlier "Things to double-check" item (#1312): for each
   * previous finding the round holds open as replaced by one of its own findings ({@link
   * FollowUpAnalyzer#REPLACED_NOTE}), the finding that replaced it, the first of the round's
   * findings that {@link FollowUpAnalyzer#replaces replaces} it as {@code
   * FollowUpAnalyzer.replacedThisRound} picks it, when the round is set to post a thread for that
   * finding ({@code setToPost}, the decision the verdict replaced the item by). Each thread is
   * named once, however many items it carries.
   */
  static List<Finding> promotedThreads(
      ReviewResult result,
      List<ReviewResponse.Finding> previousFindings,
      Predicate<Finding> setToPost) {
    return replacements(result, previousFindings, setToPost).threads();
  }

  /**
   * This round's findings that carry an earlier double-check item, each named once: {@code threads}
   * are the ones the round is set to post a thread for ({@link #promotedThreads}), {@code listed}
   * the ones that get no thread (#1831).
   */
  record Replacements(List<Finding> threads, List<Finding> listed) {}

  /**
   * {@link Replacements} of {@code result}: for each previous finding it holds open as replaced
   * ({@link FollowUpAnalyzer#REPLACED_NOTE}), the first of the round's findings that {@link
   * FollowUpAnalyzer#replaces replaces} it, split by {@code setToPost}.
   */
  static Replacements replacements(
      ReviewResult result,
      List<ReviewResponse.Finding> previousFindings,
      Predicate<Finding> setToPost) {
    var previous = previousFindings == null ? List.<ReviewResponse.Finding>of() : previousFindings;
    Set<Finding> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    var threads = new ArrayList<Finding>();
    var listed = new ArrayList<Finding>();
    for (var status : result.previousStatuses()) {
      var prior = replacedPrior(status, previous);
      if (prior == null) {
        continue;
      }
      var item = Finding.fromAiResponse(prior);
      result.findings().stream()
          .filter(finding -> FollowUpAnalyzer.replaces(finding, item, setToPost.test(finding)))
          .findFirst()
          .filter(seen::add)
          .ifPresent(finding -> (setToPost.test(finding) ? threads : listed).add(finding));
    }
    return new Replacements(List.copyOf(threads), List.copyOf(listed));
  }

  /** The item {@code status} holds open as replaced this round, or {@code null}. */
  private static ReviewResponse.Finding replacedPrior(
      ReviewResult.PreviousFindingStatus status, List<ReviewResponse.Finding> previous) {
    if (!FollowUpAnalyzer.REPLACED_NOTE.equals(status.note())) {
      return null;
    }
    if (status.fromEarlierRound()) {
      return status.earlierRound().finding();
    }
    return status.id() >= 1 && status.id() <= previous.size()
        ? previous.get(status.id() - 1)
        : null;
  }

  /**
   * The round's findings that are new: those the summary does not list as open since an earlier
   * review ({@link PrSummaryGenerator#currentState}). A double-check item replaced by this round's
   * finding is listed among the still-open findings as that finding (#969), and an exact re-raise
   * is the earlier finding by identity ({@link PrSummaryGenerator#reRaises}), so neither is
   * reported as new; both are counted under "still open". The check run counts the same set
   * (#1199).
   */
  static int newFindingCount(ReviewResult result) {
    return PrSummaryGenerator.newFindings(result).size();
  }
}
