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

import static dev.thiagogonzaga.thrillhousebot.review.BlockingStrictness.BALANCED;

import dev.thiagogonzaga.thrillhousebot.review.ai.CodeSpans;
import dev.thiagogonzaga.thrillhousebot.review.ai.SentenceBreaks;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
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
 *
 * <p>With {@code reviewTimeEnabled}, the chips line also includes a deterministic estimated review
 * time pill ({@code <15 min}, {@code 15-30 min}, or {@code 30+ min}) (#1453).
 */
record SummaryRibbon(
    boolean enabled,
    boolean impactLine,
    boolean confidence,
    BlockingStrictness strictness,
    boolean reviewTimeEnabled) {

  SummaryRibbon(boolean enabled, boolean impactLine) {
    this(enabled, impactLine, false, BALANCED, false);
  }

  SummaryRibbon(boolean enabled, boolean impactLine, boolean confidence) {
    this(enabled, impactLine, confidence, BALANCED, false);
  }

  SummaryRibbon(
      boolean enabled, boolean impactLine, boolean confidence, boolean reviewTimeEnabled) {
    this(enabled, impactLine, confidence, BALANCED, reviewTimeEnabled);
  }

  /** Closes the ribbon, so a section added under the title can be placed after it. */
  static final String END = "<!-- /thrillhousebot:ribbon -->";

  private static final int MAX_EXCERPT = 160;
  private static final double BASE_MINUTES = 2.0;
  private static final double MINUTES_PER_FILE = 1.0;
  private static final double LINES_PER_MINUTE = 50.0;
  private static final double MINUTES_PER_FINDING = 2.0;
  private static final double FOLLOW_UP_FACTOR = 0.6;
  private static final double SHORT_REVIEW_MAX_MINUTES = 15.0;
  private static final double MEDIUM_REVIEW_MAX_MINUTES = 30.0;

  /** "etc." read just before a sentence end, which {@link SentenceBreaks} never ends one at. */
  private static final Pattern ETC = Pattern.compile("(?i)\\betc\\.\\z");

  private static final int ETC_CHARS = 4;

  /** Changed-scope counts used by the review-time heuristic. */
  record DiffSize(int filesChanged, int changedLines) {}

  /** What one summary's ribbon is built from. */
  record Facts(
      ReviewResult round,
      PrSummaryGenerator.CurrentState state,
      int descriptionGaps,
      List<PrSummaryGenerator.ChangedFile> changedFiles,
      boolean large,
      String purpose,
      DiffSize diffSize) {

    Facts(
        ReviewResult round,
        PrSummaryGenerator.CurrentState state,
        int descriptionGaps,
        List<PrSummaryGenerator.ChangedFile> changedFiles,
        boolean large,
        String purpose) {
      this(round, state, descriptionGaps, changedFiles, large, purpose, new DiffSize(0, 0));
    }
  }

  String render(Facts facts) {
    var round = facts.round();
    var open = facts.state().result();
    if (!enabled) {
      return confidence
          ? confidenceSection(
              round, CiSummarySections.CONFIDENCE_MARKER, ReviewConfidence.of(round, open).marker())
          : "";
    }
    var weighed = new WeighedFindings(open.findings(), facts.state().carried(), strictness);
    var verdict = verdict(round, open, weighed);
    var sb = new StringBuilder();
    var card = verdictCard(round, verdict, weighed.blocking().size());
    // The blank line after the card ends its blockquote: the lines under it are not its text.
    sb.append(
        round.heldOnCiOnly()
            ? CiSummarySections.wrap(CiSummarySections.VERDICT, card)
            : card + "\n\n");
    sb.append(scorecard(open, facts.descriptionGaps())).append('\n');
    notBlocking(weighed).ifPresent(line -> sb.append(line).append('\n'));
    sb.append(chips(facts)).append('\n');
    if (impactLine) {
      sb.append(impact(open)).append('\n');
    }
    if (confidence) {
      sb.append(
          confidenceSection(
              round, CiSummarySections.CONFIDENCE, ReviewConfidence.of(round, open).line(weighed)));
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
   * The verdict of a round with no configured mode as a native GitHub Alert: the rewrite of a
   * CI-held summary, weighed as {@link #verdict(ReviewResult, ReviewResult, int)} weighs it.
   */
  static String verdictCard(ReviewResult round, String verdict) {
    var weighed = new WeighedFindings(round.findings(), Set.of(), BALANCED);
    return verdictCard(round, verdict, weighed.blocking().size());
  }

  /**
   * The verdict as a native GitHub Alert (#1583), coloured by {@link #alertKind}. GitHub draws an
   * alert in its own theme, so the card needs no image and reads in a dark or light page alike.
   * {@code blocking} is the number of open findings that block, the count the verdict line gives.
   */
  static String verdictCard(ReviewResult round, String verdict, int blocking) {
    return BrandChrome.alertCard(alertKind(round, blocking), List.of(verdict));
  }

  /**
   * The colour of the verdict card: red for a review that requests changes or counts a blocking
   * finding; amber when part of the review could not be trusted (a failing or unreadable CI, a diff
   * not read in full); green for an approval with nothing open; purple, the mascot's colour, for
   * every other comment.
   */
  static BrandChrome.AlertKind alertKind(ReviewResult round, int blocking) {
    if (round.reviewState() == ReviewState.REQUEST_CHANGES || blocking > 0) {
      return BrandChrome.AlertKind.CAUTION;
    }
    var failingCi = round.offendingCiChecks().stream().anyMatch(ReviewResult.CiCheck::isFailing);
    if (failingCi
        || round.ciUnreadable()
        || round.truncated()
        || round.truncation().hasFileGaps()) {
      return BrandChrome.AlertKind.WARNING;
    }
    return round.reviewState() == ReviewState.APPROVE && !round.hasIssues()
        ? BrandChrome.AlertKind.TIP
        : BrandChrome.AlertKind.IMPORTANT;
  }

  /**
   * The first line for a caller with no fold of its own and no configured mode: the rewrite of a
   * CI-held summary, whose round has no open finding for a mode to weigh. {@code fromEarlier} of
   * the findings of {@code open} are open since an earlier review.
   */
  static String verdict(ReviewResult round, ReviewResult open, int fromEarlier) {
    var line = verdict(round, open, new WeighedFindings(open.findings(), Set.of(), BALANCED));
    return fromEarlier > 0 ? line + " · " + fromEarlier + " open from an earlier review" : line;
  }

  /**
   * The first line: what the review of {@code round} posts, how many of the open findings block the
   * merge, and why the review is not an approval. {@code weighed} is the findings of {@code open},
   * which holds their counts.
   */
  private static String verdict(ReviewResult round, ReviewResult open, WeighedFindings weighed) {
    var parts = new ArrayList<String>();
    parts.add("**" + postedAs(round) + "**");
    blockingCount(round, weighed).ifPresent(parts::add);
    if (open.criticalCount() > 0) {
      parts.add(open.criticalCount() + " critical");
    }
    if (open.highCount() > 0) {
      parts.add(open.highCount() + " high");
    }
    if (!weighed.carried().isEmpty()) {
      parts.add(weighed.carried().size() + " open from an earlier review");
    }
    if (round.heldOnCiOnly()) {
      parts.add("CI hold");
    } else if (round.heldOnCoverageOnly()) {
      parts.add("partial review");
    }
    return String.join(" · ", parts);
  }

  /**
   * How many open findings block, read from {@code open} as the check title and the review body
   * read it: a count when some do, "none" when something is open and nothing blocks, by the test
   * {@link VerdictBuilder#checkTitleForResult} applies, and nothing when nothing is open.
   */
  private static Optional<String> blockingCount(ReviewResult round, WeighedFindings open) {
    var blocking = open.blocking().size();
    if (blocking > 0) {
      return Optional.of(blocking + " blocking");
    }
    var nothingOpen = open.listed().isEmpty() && round.unresolvedPreviousCount() == 0;
    // A change request has a blocker by construction. A result that claims one without, built by
    // hand or weighed under another mode than its own, gets no count: never "none" beside it.
    return nothingOpen || round.reviewState() == ReviewState.REQUEST_CHANGES
        ? Optional.empty()
        : Optional.of("none blocking");
  }

  /**
   * The line counting the critical and high findings of {@code open} that do not block, by what
   * keeps each from blocking, with the rule of the mode. Empty when every one of them blocks.
   */
  private static Optional<String> notBlocking(WeighedFindings open) {
    var held = open.notBlocking();
    if (held.isEmpty()) {
      return Optional.empty();
    }
    var hedged = open.withheldByConfidence();
    var reasons = new ArrayList<String>();
    if (!hedged.isEmpty()) {
      reasons.add(hedged.size() + " at lower confidence (" + bySeverity(hedged) + ")");
    }
    if (held.size() > hedged.size()) {
      reasons.add(held.size() - hedged.size() + " high below the severity this mode blocks on");
    }
    return Optional.of(
        "Not blocking: "
            + String.join("; ", reasons)
            + ". "
            + rule(open.strictness())
            + " (`REVIEW_BLOCKING_STRICTNESS="
            + BlockingStrictness.normalize(open.strictness().name())
            + "`).");
  }

  private static String bySeverity(List<Finding> findings) {
    var counts = new ArrayList<String>();
    var critical = findings.stream().filter(f -> f.risk() == RiskLevel.CRITICAL).count();
    if (critical > 0) {
      counts.add(critical + " critical");
    }
    if (findings.size() > critical) {
      counts.add(findings.size() - critical + " high");
    }
    return String.join(", ", counts);
  }

  /** What blocks under a mode that keeps a critical or high finding from blocking. */
  private static String rule(BlockingStrictness strictness) {
    return strictness == BlockingStrictness.LENIENT
        ? "Only a critical finding at high confidence blocks"
        : "A critical or high finding blocks only at high confidence";
  }

  /**
   * The note on a finding listed in {@code open} that is critical or high and does not block, with
   * what keeps it from blocking. Empty for any other finding.
   */
  static String notBlockingNote(Finding finding, WeighedFindings open) {
    if (!open.notBlocking().contains(finding)) {
      return "";
    }
    return open.strictness().withheldByConfidence(finding)
        ? " _("
            + finding.confidence().name().toLowerCase(Locale.ROOT)
            + " confidence, not blocking)_"
        : " _(not blocking: below the severity this mode blocks on)_";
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

  private String chips(Facts facts) {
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
    if (reviewTimeEnabled) {
      var open = facts.state().result();
      var openFindings =
          open.criticalCount() + open.highCount() + open.mediumCount() + open.lowCount();
      var diffSize = facts.diffSize() == null ? new DiffSize(0, 0) : facts.diffSize();
      chips.add(
          "`🕐 "
              + estimateReviewTime(
                  diffSize.filesChanged(),
                  diffSize.changedLines(),
                  openFindings,
                  facts.round().isFirstReview())
              + "`");
    }
    return String.join(" ", chips);
  }

  /**
   * Estimates human review time from PR size, open findings, and whether this is a first or
   * follow-up review (#1453). Zero model calls.
   *
   * <p>Formula: {@code rawMinutes = 2 + filesChanged + (changedLines / 50.0) + (openFindings * 2)};
   * on a follow-up review, {@code rawMinutes * 0.6}. Mapped to {@code <15 min} (&lt; 15 min),
   * {@code 15-30 min} ([15, 30) min), or {@code 30+ min} (&ge; 30 min).
   */
  static String estimateReviewTime(
      int filesChanged, int changedLines, int openFindings, boolean firstReview) {
    var files = Math.max(0, filesChanged);
    var lines = Math.max(0, changedLines);
    var findings = Math.max(0, openFindings);
    var rawMinutes =
        BASE_MINUTES
            + (files * MINUTES_PER_FILE)
            + (lines / LINES_PER_MINUTE)
            + (findings * MINUTES_PER_FINDING);
    var minutes = firstReview ? rawMinutes : rawMinutes * FOLLOW_UP_FACTOR;
    if (minutes < SHORT_REVIEW_MAX_MINUTES) {
      return "<15 min";
    }
    if (minutes < MEDIUM_REVIEW_MAX_MINUTES) {
      return "15-30 min";
    }
    return "30+ min";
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
      first = EvidenceText.cut(first, MAX_EXCERPT + 1);
    } else if (first.equals(text)) {
      return Optional.empty();
    }
    return Optional.of(MarkdownSafe.proseLine(first));
  }

  /**
   * Where the first sentence of {@code text} ends, or its length when no sentence ends in it. A
   * sentence end inside a code span does not end it: the span would be left open, so the search
   * goes on after that span.
   */
  private static int firstSentenceEnd(String text) {
    var spans = CodeSpans.spans(text);
    var end = 1;
    while (end < text.length()) {
      if (text.charAt(end) == ' ' && endsSentence(text, end)) {
        var outside = CodeSpans.endAt(end, spans);
        if (outside == end) {
          return end;
        }
        end = outside;
      }
      end++;
    }
    return text.length();
  }

  private static boolean endsSentence(String text, int end) {
    return SentenceBreaks.endsSentenceAt(text, end)
        || ETC.matcher(text.substring(Math.max(0, end - ETC_CHARS - 1), end)).find();
  }
}
