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

import dev.thiagogonzaga.thrillhousebot.review.ai.SentenceBreaks;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The scannable block under the summary title (#1446, #1450): the verdict, the open findings by
 * severity, a few facts about the change and the first sentence of its purpose. All of it comes
 * from what the review already holds, with no model call of its own.
 *
 * <p>With {@code confidence}, the block also carries the round's {@link ReviewConfidence} (#1456):
 * a visible line in the ribbon, or its hidden marker alone when the ribbon is off.
 *
 * <p>{@code strictness} is the mode the verdict was computed under. The ribbon gives the number of
 * findings that block under it, the one the check run's title gives, and names the critical and
 * high findings that do not block, with the rule that leaves them out.
 */
record SummaryRibbon(
    boolean enabled, boolean impactLine, boolean confidence, BlockingStrictness strictness) {

  SummaryRibbon(boolean enabled, boolean impactLine) {
    this(enabled, impactLine, false);
  }

  SummaryRibbon(boolean enabled, boolean impactLine, boolean confidence) {
    this(enabled, impactLine, confidence, BlockingStrictness.BALANCED);
  }

  /** Closes the ribbon, so a section added under the title can be placed after it. */
  static final String END = "<!-- /thrillhousebot:ribbon -->";

  private static final int MAX_EXCERPT = 160;

  /** "etc." read just before a sentence end, which {@link SentenceBreaks} never ends one at. */
  private static final Pattern ETC = Pattern.compile("\\b(?i:etc)\\.\\z");

  private static final int ETC_CHARS = 4;

  /** What one summary's ribbon is built from. */
  record Facts(
      ReviewResult round,
      PrSummaryGenerator.CurrentState state,
      int descriptionGaps,
      List<PrSummaryGenerator.ChangedFile> changedFiles,
      boolean large,
      String purpose) {}

  String render(Facts facts) {
    var round = facts.round();
    var open = facts.state().result();
    if (!enabled) {
      return confidence
          ? confidenceSection(
              round, CiSummarySections.CONFIDENCE_MARKER, ReviewConfidence.of(round, open).marker())
          : "";
    }
    var verdict = verdict(round, open, facts.state().carried().size(), strictness);
    var sb = new StringBuilder();
    sb.append(
        round.heldOnCiOnly()
            ? CiSummarySections.wrap(CiSummarySections.VERDICT, verdict)
            : verdict + "\n");
    sb.append(scorecard(open, facts.descriptionGaps())).append('\n');
    notBlocking(open, strictness).ifPresent(line -> sb.append(line).append('\n'));
    sb.append(chips(facts)).append('\n');
    if (impactLine) {
      sb.append(impact(open)).append('\n');
    }
    if (confidence) {
      sb.append(
          confidenceSection(
              round,
              CiSummarySections.CONFIDENCE,
              ReviewConfidence.of(round, open).line(open, strictness)));
    }
    sb.append('\n');
    excerpt(facts.purpose()).ifPresent(sentence -> sb.append("> ").append(sentence).append("\n\n"));
    return sb.append(END).append("\n\n").toString();
  }

  /** A CI-held round's score changes when CI completes, so it is marked for that rewrite. */
  private static String confidenceSection(ReviewResult round, String section, String content) {
    return round.heldOnCiOnly() ? CiSummarySections.wrap(section, content) : content + "\n";
  }

  /**
   * {@link #verdict(ReviewResult, ReviewResult, int, BlockingStrictness)} under the default mode,
   * for a caller with no configured one: the rewrite of a CI-held summary, whose round has no open
   * finding for a mode to weigh.
   */
  static String verdict(ReviewResult round, ReviewResult open, int fromEarlier) {
    return verdict(round, open, fromEarlier, BlockingStrictness.BALANCED);
  }

  /**
   * The first line: what the review of {@code round} posts, how many of the open findings block the
   * merge under {@code strictness}, and why the review is not an approval.
   */
  static String verdict(
      ReviewResult round, ReviewResult open, int fromEarlier, BlockingStrictness strictness) {
    var parts = new ArrayList<String>();
    parts.add("**" + postedAs(round) + "**");
    blockingCount(round, open, strictness).ifPresent(parts::add);
    if (open.criticalCount() > 0) {
      parts.add(open.criticalCount() + " critical");
    }
    if (open.highCount() > 0) {
      parts.add(open.highCount() + " high");
    }
    if (fromEarlier > 0) {
      parts.add(fromEarlier + " open from an earlier review");
    }
    if (round.heldOnCiOnly()) {
      parts.add("CI hold");
    }
    return String.join(" · ", parts);
  }

  /**
   * How many open findings block, as {@link VerdictBuilder#checkTitleForResult} gives it: a count
   * on a change request, and "none" on any other review that has open findings, whatever grade the
   * summary lists them at. Nothing when no finding is open, and nothing on a change request whose
   * blocking set is empty, where the check title gives no count either.
   */
  private static Optional<String> blockingCount(
      ReviewResult round, ReviewResult open, BlockingStrictness strictness) {
    if (open.findings().isEmpty()) {
      return Optional.empty();
    }
    if (round.reviewState() != ReviewState.REQUEST_CHANGES) {
      return Optional.of("none blocking");
    }
    var blocking = open.findings().stream().filter(strictness::isBlocking).count();
    return blocking > 0 ? Optional.of(blocking + " blocking") : Optional.empty();
  }

  /**
   * The line counting the critical and high findings of {@code open} that do not block. It states
   * the rule of {@code strictness} when that rule is what leaves one of them out. Empty when every
   * one of them blocks.
   */
  private static Optional<String> notBlocking(ReviewResult open, BlockingStrictness strictness) {
    var held = open.findings().stream().filter(f -> heldBack(f, open, strictness)).toList();
    if (held.isEmpty()) {
      return Optional.empty();
    }
    var counts = new ArrayList<String>();
    var critical = held.stream().filter(f -> f.risk() == RiskLevel.CRITICAL).count();
    if (critical > 0) {
      counts.add(critical + " critical");
    }
    if (held.size() > critical) {
      counts.add(held.size() - critical + " high");
    }
    var line = "Not blocking: " + String.join(", ", counts) + ".";
    if (held.stream().allMatch(strictness::isBlocking)) {
      return Optional.of(line);
    }
    return Optional.of(
        line
            + " "
            + rule(strictness)
            + " (`REVIEW_BLOCKING_STRICTNESS="
            + BlockingStrictness.normalize(strictness.name())
            + "`).");
  }

  /**
   * Whether {@code finding} is critical or high and does not block: the findings a reader counting
   * by severity would take for blockers. Nothing blocks on a review that is not a change request;
   * on one that is, {@code strictness} decides, and under the lenient mode that leaves out a high
   * finding at any confidence.
   */
  private static boolean heldBack(
      Finding finding, ReviewResult open, BlockingStrictness strictness) {
    var severe = finding.risk() == RiskLevel.CRITICAL || finding.risk() == RiskLevel.HIGH;
    var blocks =
        open.reviewState() == ReviewState.REQUEST_CHANGES && strictness.isBlocking(finding);
    return severe && !blocks;
  }

  /** What blocks under a mode whose rule holds a critical or high finding back; strict has none. */
  private static String rule(BlockingStrictness strictness) {
    return strictness == BlockingStrictness.LENIENT
        ? "Only a critical finding at high confidence blocks"
        : "A critical or high finding blocks only at high confidence";
  }

  /**
   * The note on a finding of {@code open} that is critical or high and does not block, naming its
   * confidence when that is what holds it back under {@code strictness}. Empty for any other
   * finding.
   */
  static String notBlockingNote(Finding finding, ReviewResult open, BlockingStrictness strictness) {
    if (!heldBack(finding, open, strictness)) {
      return "";
    }
    return strictness.withheldByConfidence(finding)
        ? " _("
            + finding.confidence().name().toLowerCase(Locale.ROOT)
            + " confidence, not blocking)_"
        : " _(not blocking)_";
  }

  /** A review with findings is never posted as an approval, whatever its verdict. */
  private static String postedAs(ReviewResult round) {
    if (round.reviewState() == ReviewState.REQUEST_CHANGES) {
      return "Request changes";
    }
    return round.reviewState() == ReviewState.APPROVE && !round.hasIssues() ? "Approve" : "Comment";
  }

  private static String scorecard(ReviewResult open, int descriptionGaps) {
    var line =
        new StringBuilder("🔴 Critical ")
            .append(open.criticalCount())
            .append(" · 🟠 High ")
            .append(open.highCount())
            .append(" · 🟡 Medium ")
            .append(open.mediumCount())
            .append(" · 🔵 Low ")
            .append(open.lowCount());
    var doubleCheck = open.doubleCheckFindings().size();
    if (doubleCheck > 0) {
      line.append(" · Double-check ").append(doubleCheck);
    }
    if (descriptionGaps > 0) {
      line.append(" · Description gaps ").append(descriptionGaps);
    }
    var scan =
        open.findings().stream()
            .filter(f -> SecurityScan.raisedByScan(f.title(), f.description()))
            .count();
    if (scan > 0) {
      line.append(" · Scan findings ").append(scan);
    }
    return line.toString();
  }

  private static String chips(Facts facts) {
    var chips = new ArrayList<String>();
    var tests =
        facts.changedFiles() != null
            && facts.changedFiles().stream()
                .anyMatch(f -> !f.pureRename() && ReviewDiffFormatter.isTestFile(f.path()));
    if (tests) {
      chips.add("`Tests touched`");
    }
    chips.add(facts.round().isFirstReview() ? "`First review`" : "`Follow-up`");
    if (facts.large()) {
      chips.add("`Large PR`");
    }
    return String.join(" ", chips);
  }

  /** The highest severity still open, with how many findings carry it. */
  private static String impact(ReviewResult open) {
    var counts =
        new int[] {open.criticalCount(), open.highCount(), open.mediumCount(), open.lowCount()};
    var levels = new String[] {"critical", "high", "medium", "low"};
    for (var i = 0; i < counts.length; i++) {
      if (counts[i] > 0) {
        return "Impact: **%s** (%d %s %s open)"
            .formatted(levels[i], counts[i], levels[i], counts[i] == 1 ? "finding" : "findings");
      }
    }
    return "Impact: **none** (no open findings)";
  }

  /**
   * The first sentence of {@code purpose}, cut to {@value #MAX_EXCERPT} characters; empty when that
   * is the whole of it and fits, which "What this PR does" prints right below. A first sentence
   * longer than the limit is shown cut even when it is the whole of the purpose. The sentence ends
   * where {@link SentenceBreaks} ends one and a space follows, so the period of an abbreviation or
   * of a title does not end it; the period of "etc." does, since "etc." more often closes a
   * sentence than not and the excerpt is capped either way.
   */
  private static Optional<String> excerpt(String purpose) {
    if (purpose == null || purpose.isBlank()) {
      return Optional.empty();
    }
    var text = purpose.strip().replaceAll("\\s+", " ");
    var first = text.substring(0, firstSentenceEnd(text));
    if (first.length() > MAX_EXCERPT) {
      var cut = first.lastIndexOf(' ', MAX_EXCERPT);
      first = first.substring(0, cut > 0 ? cut : MAX_EXCERPT) + "…";
    } else if (first.equals(text)) {
      return Optional.empty();
    }
    return Optional.of(MarkdownSafe.inline(first));
  }

  /** Where the first sentence of {@code text} ends, or its length when no sentence ends in it. */
  private static int firstSentenceEnd(String text) {
    for (var end = 1; end < text.length(); end++) {
      if (text.charAt(end) == ' ' && endsSentence(text, end)) {
        return end;
      }
    }
    return text.length();
  }

  private static boolean endsSentence(String text, int end) {
    return SentenceBreaks.endsSentenceAt(text, end)
        || ETC.matcher(text.substring(Math.max(0, end - ETC_CHARS - 1), end)).find();
  }
}
