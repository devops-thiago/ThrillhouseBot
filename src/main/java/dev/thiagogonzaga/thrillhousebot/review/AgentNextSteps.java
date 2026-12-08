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
import dev.thiagogonzaga.thrillhousebot.review.ReviewResult.CiCheck;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Opt-in procedural subsection for agents reading the pull request summary (#1442). It is
 * deterministic, carries no titles in the machine-readable manifest, and never makes a model call.
 */
final class AgentNextSteps {

  /** Visible heading, placed directly under {@link PrSummaryGenerator#SUMMARY_HEADING}. */
  static final String SECTION_HEADING = "### 🤖 Agent next steps";

  /**
   * Hidden line fingerprinting the head this summary was written for; paired with the prior edit.
   */
  static final String HEAD_MARKER_PREFIX = "<!-- thrillhousebot:head=";

  private static final String MARKER_SUFFIX = " -->";

  private static final Pattern HEAD_MARKER =
      Pattern.compile(
          Pattern.quote(HEAD_MARKER_PREFIX) + "([0-9a-fA-F]+)" + Pattern.quote(MARKER_SUFFIX));

  private static final int SHORT_SHA_LEN = 7;

  /** Cap on file:line rows and {@code resolved} hints so the section stays small. */
  static final int MAX_LISTED_FINDINGS = 10;

  private AgentNextSteps() {}

  static String headMarker(String commitSha) {
    if (commitSha == null || commitSha.isBlank()) {
      return "";
    }
    return HEAD_MARKER_PREFIX + commitSha.strip().toLowerCase(Locale.ROOT) + MARKER_SUFFIX;
  }

  /**
   * The head an earlier summary was written for, or {@code null}: what the head line among the
   * lines the summary opens with holds ({@link ReadBackMarkers#header}).
   */
  static String parsePriorHead(String summaryBody) {
    if (summaryBody == null) {
      return null;
    }
    return ReadBackMarkers.header(summaryBody).stream()
        .map(HEAD_MARKER::matcher)
        .filter(Matcher::matches)
        .map(head -> head.group(1).toLowerCase(Locale.ROOT))
        .findFirst()
        .orElse(null);
  }

  /**
   * Inserts {@code section} after the summary heading, or after the ribbon when there is one, so it
   * precedes the overview paragraphs. The heading is not necessarily the first line: coverage,
   * degradation and confidence banners are prepended above it and stay there.
   */
  static String embedAfterHeading(String summaryMarkdown, String section) {
    if (section == null || section.isBlank()) {
      return summaryMarkdown;
    }
    if (summaryMarkdown == null || summaryMarkdown.isBlank()) {
      return section;
    }
    var headingEnd = PrSummaryGenerator.headingEnd(summaryMarkdown);
    if (headingEnd < 0) {
      return section + "\n\n" + summaryMarkdown;
    }
    var insertAt = afterRibbon(summaryMarkdown, headingEnd);
    return summaryMarkdown.substring(0, insertAt)
        + section
        + "\n\n"
        + summaryMarkdown.substring(insertAt);
  }

  /**
   * Where the text under the ribbon starts, or {@code from} for a summary without one. The ribbon
   * ends at the first line that is its closing marker with an empty line under it, outside every
   * fenced block ({@link PostedFences}): a summary without a ribbon can still quote that marker.
   */
  private static int afterRibbon(String summaryMarkdown, int from) {
    var lines = Arrays.asList(summaryMarkdown.substring(from).split("\n", -1));
    var code = PostedFences.inCode(lines);
    var at = from;
    for (int i = 0; i + 2 < lines.size(); i++) {
      at += lines.get(i).length() + 1;
      if (!code.get(i) && lines.get(i).equals(SummaryRibbon.END) && lines.get(i + 1).isEmpty()) {
        return at + 1;
      }
    }
    return from;
  }

  static String render(
      ReviewResult round,
      String commitSha,
      String priorHeadSha,
      PrSummaryGenerator.CurrentState state,
      String manifestLine,
      BotIdentity botIdentity,
      Function<Finding, ManifestThreads.Presence> thread) {
    var findings = state.result().findings();
    var sb = new StringBuilder();
    sb.append(SECTION_HEADING).append("\n\n");
    appendHead(sb, commitSha, priorHeadSha);
    appendOpenWork(sb, findings.size(), manifestLine, findings);
    if (round.heldOnCiOnly()) {
      sb.append(CiSummarySections.wrap(CiSummarySections.AGENT_CI, heldCiText(round)));
    } else {
      appendCi(sb, round);
      appendSuggestedCommands(sb, round, withoutAKnownThread(findings, thread), botIdentity);
    }
    appendInteractionCheatsheet(sb, botIdentity);
    return sb.toString().stripTrailing();
  }

  private static void appendHead(StringBuilder sb, String commitSha, String priorHeadSha) {
    sb.append("**Head:** ");
    if (commitSha == null || commitSha.isBlank()) {
      sb.append("unknown\n\n");
      return;
    }
    var normalized = commitSha.strip().toLowerCase(Locale.ROOT);
    var shortSha =
        normalized.length() <= SHORT_SHA_LEN ? normalized : normalized.substring(0, SHORT_SHA_LEN);
    sb.append('`').append(shortSha).append('`');
    if (priorHeadSha == null) {
      sb.append(" (no prior head fingerprint on this pull request)");
    } else if (priorHeadSha.equalsIgnoreCase(normalized)) {
      sb.append(" (unchanged since last summary)");
    } else {
      sb.append(" (new since last summary)");
    }
    sb.append("\n\n");
  }

  private static void appendOpenWork(
      StringBuilder sb, int openCount, String manifestLine, List<Finding> findings) {
    sb.append("**Open findings:** ").append(openCount);
    if (openCount == 0) {
      sb.append("\n\n");
      return;
    }
    sb.append("\n");
    if (manifestHasEntries(manifestLine)) {
      sb.append(
          "- Parse the `thrillhousebot:findings` line at the top of this same comment for"
              + " `key`, `file`, `line`, `thread` and `carried`.\n");
    } else {
      int shown = 0;
      for (Finding f : findings) {
        if (shown >= MAX_LISTED_FINDINGS) {
          sb.append("- … and ")
              .append(openCount - shown)
              .append(" more (re-run `/review` after fixes).\n");
          break;
        }
        var key = SuggestionFormatter.findingKey(f.file(), f.line(), f.title());
        var where = location(f);
        sb.append("- ");
        if (where != null) {
          sb.append(where).append(' ');
        }
        sb.append("(key `").append(key).append("`)");
        if (!f.postsInline()) {
          sb.append(" — double-check only");
        }
        sb.append('\n');
        shown++;
      }
    }
    sb.append('\n');
  }

  /**
   * The finding's {@code path:line} as a name the bot did not write ({@link
   * MarkdownSafe#codeSpan}), the form a maintainer's {@code resolved} comment names it by when
   * copied, or {@code null} when the finding has no file. A command cannot name that finding by a
   * path, and a bare {@code :line} is also the end of a real path.
   */
  private static String location(Finding f) {
    if (f.file() == null || f.file().isBlank()) {
      return null;
    }
    return MarkdownSafe.codeSpan(f.file() + ":" + f.line());
  }

  private static boolean manifestHasEntries(String manifestLine) {
    return manifestLine != null && !manifestLine.isBlank() && manifestLine.contains("{\"key\"");
  }

  /**
   * The CI line and commands of a verdict with no open finding, which is what a CI hold is: the
   * part {@link CiSummarySections} rewrites when the hold is released or kept.
   */
  static String heldCiText(ReviewResult result) {
    var sb = new StringBuilder();
    appendCi(sb, result);
    if (!ciGreen(result)) {
      appendFixCi(sb);
    }
    return sb.toString();
  }

  private static boolean ciGreen(ReviewResult result) {
    return result.offendingCiChecks().isEmpty() && !result.ciUnreadable();
  }

  private static void appendFixCi(StringBuilder sb) {
    sb.append("**Suggested commands:**\n- Fix failing CI, then `/review`.\n\n");
  }

  private static void appendCi(StringBuilder sb, ReviewResult result) {
    sb.append("**CI:** ");
    if (result.offendingCiChecks().isEmpty()) {
      if (result.ciUnreadable()) {
        sb.append("status could not be read — confirm locally before merging.\n\n");
      } else {
        sb.append("required checks green.\n\n");
      }
      return;
    }
    // A name holding a pipe is posted as a code element many times its length, so the line also
    // stops naming at a length: the first check is always named, the rest are counted.
    var checks = new ArrayList<String>();
    int length = 0;
    for (CiCheck check : result.namedCiChecks()) {
      var named = check.postedName() + " " + check.outcome();
      if (!checks.isEmpty() && length + named.length() > MAX_CI_LINE_CHARS) {
        break;
      }
      checks.add(named);
      length += named.length() + CHECK_SEPARATOR.length();
    }
    sb.append(String.join(CHECK_SEPARATOR, checks));
    int notNamed = result.offendingCiChecks().size() - checks.size();
    if (notNamed > 0) {
      sb.append(", and ").append(notNamed).append(" more");
    }
    sb.append(".\n\n");
  }

  private static final String CHECK_SEPARATOR = ", ";

  /**
   * Characters of named checks the CI line holds: room for {@link ReviewResult#MAX_CI_CHECKS_NAMED}
   * names of the clipped length in a code span, which is every name a workflow would give.
   */
  static final int MAX_CI_LINE_CHARS = 2_800;

  /**
   * The open findings and, of them, the ones not known to have a thread, by the one answer every
   * surface gives ({@link ManifestThreads.Presence}): never the grade, which rates a finding for a
   * thread it may not have got. One whose thread could not be told is listed too, since the command
   * clears it whether or not it has one.
   */
  private record Open(List<Finding> all, List<Finding> unthreaded) {}

  private static Open withoutAKnownThread(
      List<Finding> findings, Function<Finding, ManifestThreads.Presence> thread) {
    return new Open(
        findings,
        findings.stream()
            .filter(finding -> thread.apply(finding) != ManifestThreads.Presence.PRESENT)
            .toList());
  }

  private static void appendSuggestedCommands(
      StringBuilder sb, ReviewResult result, Open open, BotIdentity botIdentity) {
    if (!ciGreen(result)) {
      appendFixCi(sb);
      return;
    }
    if (open.all().isEmpty()) {
      return;
    }
    sb.append("**Suggested commands:**\n");
    sb.append("- After addressing findings: `/review` or @")
        .append(botIdentity.primaryMention())
        .append(" review\n");
    // One command per finding not known to have a thread. With a thread for every finding there
    // is none to give: the fixed reference below lists the command for whoever needs it.
    var shown = 0;
    for (Finding f : open.unthreaded()) {
      var where = location(f);
      if (where != null && shown < MAX_LISTED_FINDINGS) {
        shown++;
        sb.append("- @")
            .append(botIdentity.primaryMention())
            .append(" resolved ")
            .append(where)
            .append(" — ")
            .append(MarkdownSafe.inline(f.title()))
            .append('\n');
      }
    }
    sb.append('\n');
  }

  /**
   * Fixed maintainer and agent reference. Stays deterministic so consumers need no repository
   * AGENTS.md or README.
   */
  private static void appendInteractionCheatsheet(StringBuilder sb, BotIdentity botIdentity) {
    sb.append("**")
        .append(MarkdownSafe.inline(botIdentity.displayName()))
        .append(" on this pull request** (comment on the PR");
    sb.append(" — write access required except `/help`):\n");
    sb.append("- `/review` or @")
        .append(botIdentity.primaryMention())
        .append(" review — run or re-run a full review");
    sb.append(" after fixes or when you need a fresh pass on the current head\n");
    sb.append(
        "- `/summary` — post the one-per-PR summary comment again if it was deleted (no-op when one"
            + " is already present)\n");
    sb.append("- `/help` — list every command (any reviewer may run this)\n");
    sb.append("- `@")
        .append(botIdentity.primaryMention())
        .append(" resolved <path>:<line> — <title>` — ")
        .append(
            "mark a finding settled when it has no inline thread; takes effect on the **next**"
                + " review, not immediately\n");
    sb.append("- `@")
        .append(botIdentity.primaryMention())
        .append(" declined <path>:<line> — <title>` plus your reason — ")
        .append("justify keeping a finding open; evaluated on the next review\n");
    sb.append("- `/resolve` — resolve the bot's **inline review threads** only (different from @")
        .append(botIdentity.primaryMention())
        .append(" resolved above)\n");
    sb.append(
            "- Pushes can auto-review when the bot is not paused and label/author gates allow; a manual")
        .append(" `/review` always runs\n");
    sb.append(
            "- Machine-readable open findings: the hidden `thrillhousebot:findings` line at the top of")
        .append(" this comment (`key`, `file`, `line`, `thread`, `carried`)\n");
  }
}
