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
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Names the previous findings a follow-up round closed, for every surface that reports the closure.
 *
 * <p>Each entry carries the {@code path:line} locator and the title — the same two identifiers an
 * {@code @thrillhousebot resolved} directive uses to name a finding (#548), so a maintainer can
 * read the match straight off the surface (#714). Without them a round published a bare count and
 * nothing anywhere said <em>which</em> finding closed: the maintainer had to diff the PR's thread
 * state across rounds to find out, and one who named several findings in a single directive could
 * not tell which the reviewer matched and which it silently skipped — matching is by {@code
 * path:line} plus title and the guards reject several spellings, so a skip is a real outcome.
 *
 * <p>Shared by the opt-in follow-up delta section and the default review body because the delta
 * alone did not reach a default install: it is gated on {@code
 * thrillhousebot.review.follow-up-summary .enabled}, which defaults to false, and the other naming
 * surface — a reply on the closed finding's thread — does not exist for a finding published with no
 * thread at all (#712). That threadless finding is exactly the one the clearing directive is the
 * only available action for (#709), so it is where the attribution is needed most and where it was
 * missing (#737). The review body posts on every round with something to say and is behind no flag,
 * so the names ride it.
 *
 * <p>Every finding the {@code resolved} count covers is named, not only the directive-cleared ones:
 * the list has to add up to the integer it explains, and a fix that landed is just as unnamed
 * without it. Ids are 1-based positions in the previous round, so an id outside that list names
 * nothing and is skipped rather than guessed at — the count stays authoritative either way. A
 * finding raised before the previous round has no id there: one the round closed (its code left the
 * diff, or a maintainer cleared it) is named from the finding its status carries, once, since the
 * round records the close and a later round no longer carries it (#1066).
 */
final class ClosedFindingNames {

  private ClosedFindingNames() {}

  /**
   * How many closed findings a surface names before rolling the rest up as a count. Matches the
   * bound {@code ReviewResult.nameList} puts on the coverage disclosure's file names, for the same
   * reason: one comment carries all of this, and a PR can close many findings in one round.
   */
  static final int NAMED_LIMIT = 10;

  /**
   * Opening words of the review-body section, under {@code botName}. This section is the bot's own
   * prose about findings it has just closed, so a later round must never read it back as "issues
   * flagged in the previous review" and re-open them (#455): it finds the section by the {@link
   * ReadBackMarkers#PREVIOUS_START} line above these words.
   */
  static String reviewBodyLeadIn(String botName) {
    return botName + " closed ";
  }

  /**
   * {@link #reviewBodyLeadIn} as sections posted before the marker (#1260) open, under the
   * product's name: {@code FollowUpAnalyzer.isSelfAuthoredStatusBody} still recognizes them by it,
   * so it stays word for word.
   */
  static final String REVIEW_BODY_LEAD_IN = "ThrillhouseBot closed ";

  /** The status a fixed finding closes under. */
  static final String RESOLVED = "resolved";

  /** The status a finding whose code left the diff closes under (#1318). */
  static final String SUPERSEDED = "superseded";

  /**
   * The status a finding closes under when a maintainer declined it (#1410). The model's word alone
   * closes none ({@link FollowUpAnalyzer#withoutUnconfirmedDeclines}).
   */
  static final String JUSTIFIED = "justified";

  /**
   * The review-body section naming this round's closures, or an empty string when nothing can be
   * named. Renders the round's resolved and superseded counts together ({@link
   * ReviewResult#resolvedPreviousCount()}, {@link ReviewResult#supersededPreviousCount()}) above
   * the names, resolved first, the order the delta comment puts them in.
   */
  static String reviewBodySection(
      ReviewResult result, List<ReviewResponse.Finding> previousFindings, BotIdentity botIdentity) {
    var bullets =
        bulletList(result, previousFindings, "", RESOLVED)
            + bulletList(result, previousFindings, "", SUPERSEDED);
    if (bullets.isEmpty()) {
      return "";
    }
    return ReadBackMarkers.PREVIOUS_START
        + "\n"
        + reviewBodyLeadIn(BrandChrome.proseName(botIdentity))
        + (result.resolvedPreviousCount() + result.supersededPreviousCount())
        + " previous finding(s) this round:\n\n"
        + bullets
        + ReadBackMarkers.PREVIOUS_END;
  }

  /**
   * The bullet list naming each finding the round gave {@code closedAs} ({@link #RESOLVED} or
   * {@link #SUPERSEDED}), one {@code path:line} — title line each at {@code indent}, or an empty
   * string when none can be named.
   */
  static String bulletList(
      ReviewResult result,
      List<ReviewResponse.Finding> previousFindings,
      String indent,
      String closedAs) {
    return bullets(
        closed(result, previousFindings, closedAs).stream()
            .map(ClosedFindingNames::describe)
            .toList(),
        indent);
  }

  /**
   * The findings the round gave {@code closedAs} (a status above): the effective previous round's,
   * by their id into {@code previousFindings}, then the earlier rounds', in status order. The
   * summary leaves out a Description vs. Implementation bullet that restates a resolved one
   * (#1387).
   */
  static List<ReviewResponse.Finding> closed(
      ReviewResult result, List<ReviewResponse.Finding> previousFindings, String closedAs) {
    return closures(result, previousFindings, closedAs).stream().map(Closure::finding).toList();
  }

  /** A finding the round closed, with the note on the status that closed it. */
  record Closure(ReviewResponse.Finding finding, String note) {}

  /**
   * {@link #closed} with each close's note: the one selection every surface that names closed
   * findings reads.
   */
  static List<Closure> closures(
      ReviewResult result, List<ReviewResponse.Finding> previousFindings, String closedAs) {
    var previous = previousFindings == null ? List.<ReviewResponse.Finding>of() : previousFindings;
    var closures = new ArrayList<Closure>();
    for (var status : result.previousStatuses()) {
      // A status from an earlier round is never named here, whatever id it carries: its finding
      // travels on the status itself.
      if (closedAs.equalsIgnoreCase(status.status())
          && !status.fromEarlierRound()
          && status.id() >= 1
          && status.id() <= previous.size()) {
        closures.add(new Closure(previous.get(status.id() - 1), status.note()));
      }
    }
    // An earlier round's finding carries itself, not an id into the previous round (#1066).
    for (var status : result.earlierRoundClosingStatuses(closedAs)) {
      closures.add(new Closure(status.earlierRound().finding(), status.note()));
    }
    if (JUSTIFIED.equalsIgnoreCase(closedAs)) {
      for (var status : result.newlyDeclined()) {
        closures.add(new Closure(status.earlierRound().finding(), status.note()));
      }
    }
    return closures;
  }

  /**
   * The bullet list naming each of {@code findings}, one {@code path:line} — title line each at
   * {@code indent}, bounded the way the closed-findings list is; an empty string when there are
   * none. The delta section names this round's threads that carry earlier double-check items with
   * it (#1312).
   */
  static String bulletList(List<Finding> findings, String indent) {
    return bullets(
        findings.stream().map(f -> describe(f.file(), f.line(), f.title())).toList(), indent);
  }

  private static String bullets(List<String> named, String indent) {
    if (named.isEmpty()) {
      return "";
    }
    var sb = new StringBuilder();
    for (var entry : named.subList(0, Math.min(named.size(), NAMED_LIMIT))) {
      sb.append(indent).append("- ").append(entry).append("\n");
    }
    if (named.size() > NAMED_LIMIT) {
      sb.append(indent).append("- …and ").append(named.size() - NAMED_LIMIT).append(" more\n");
    }
    return sb.toString();
  }

  /**
   * One closed finding as {@code `path:line` — title}. Both halves go through {@link MarkdownSafe}:
   * they are model-authored text spliced into a list item, and a raw newline or backtick would
   * restructure the surface. A finding with no title renders as the bare locator rather than a
   * dangling dash — the locator alone still identifies it.
   */
  private static String describe(ReviewResponse.Finding finding) {
    return describe(finding.file(), finding.line(), finding.title());
  }

  /**
   * A finding's {@code path:line} posted as a name ({@link MarkdownSafe#codeSpan}). A finding with
   * no file has only the colon and its line, as the review body's list writes it ({@code
   * ReviewPublisher.location}).
   */
  static String locator(String file, int line) {
    return MarkdownSafe.codeSpan(Objects.requireNonNullElse(file, "") + ":" + line);
  }

  /** The row naming one finding, shared with the still-open list ({@link OpenFindingNames}). */
  static String describe(String file, int line, String rawTitle) {
    var locator = MarkdownSafe.inlineCode(file + ":" + line);
    var title = MarkdownSafe.inline(rawTitle);
    return title.isBlank() ? "`" + locator + "`" : "`" + locator + "` — " + title;
  }
}
