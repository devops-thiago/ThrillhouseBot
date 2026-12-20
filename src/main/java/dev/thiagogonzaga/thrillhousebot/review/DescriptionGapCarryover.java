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
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage;
import dev.thiagogonzaga.thrillhousebot.review.ai.DescriptionGapLabels;
import dev.thiagogonzaga.thrillhousebot.review.ai.PrReviewPrompts;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Carries the Description vs. Implementation gaps across review rounds (#923), the way #917 carries
 * the findings still open.
 *
 * <p>The summary comment is edited in place every round (#868), and its gap list used to be only
 * what the round's summary call happened to return. A call that did not repeat a linked-issue gap
 * an earlier round had listed erased it; when the gaps it did return all restated findings, the
 * section then said every mismatch was reported as a finding below, over a gap no finding covered.
 *
 * <p>The carried set is what the previous round <em>listed</em>, read back from the bot's own
 * summary comment: gaps that collapsed onto a finding there are carried by that finding and leave
 * with it, so only the bullets a reader actually saw are carried. A carried gap stays until one of:
 *
 * <ul>
 *   <li>the summary call names it in {@code addressed_gaps} with what now shows it resolved. The
 *       call re-evaluates the carried list, since only it reads the current description and file
 *       list, but silence keeps a gap: leaving a gap out of its answer is exactly the failure being
 *       fixed, so it is never read as a resolution. On the head the previous round reviewed that
 *       answer is not taken (#964): nothing the call can read has changed there;
 *   <li>the PR text was edited since the round that listed it (told by the fingerprint the summary
 *       comment carries, {@link #prTextMarker}) and it is a description gap, not a linked-issue one
 *       (#1196): it was judged against a description that no longer exists, so the call is not
 *       asked about it and judges the description afresh, as on a first review. A gap it still
 *       finds it reports again. A linked-issue gap is carried as before, since only the code can
 *       settle it;
 *   <li>the PR text changed since the round that listed it and now holds the passage the gap quoted
 *       as missing ("the description never mentions '…'", {@link
 *       DescriptionGapScreen#omissionCovered});
 *   <li>it fails the {@link DescriptionGapScreen}: it quotes as the description's claim a passage
 *       the description does not contain, or cites neither the description nor a linked issue
 *       (#946, #964), or only guesses at a mismatch ("may be", "in which case", #1127), which is
 *       judged even with no PR text known. The call's own gaps go through the same screen;
 *   <li>it is a {@code Linked issue #N} gap and the pull request's linked issues, read this round,
 *       no longer include {@code #N}. With no linked issues read at all (the feature off, or the
 *       read failed) nothing is dropped on that ground, since nothing can be judged;
 *   <li>the round reports the same gap again: the fresh wording replaces the carried one;
 *   <li>it restates a finding the round resolved ({@link #withoutResolved}, #1387).
 * </ul>
 *
 * <p>The merge itself is deterministic and runs after the summary call, like the finding merge of
 * #917. The call's input grows by at most {@value #MAX_PROMPTED_GAPS} labelled gaps of at most
 * {@value #MAX_PROMPT_GAP_CHARS} characters each, counted in the summary clamps with the rest of
 * its guidance. That bound applies to what the call is asked about, never to what is carried: every
 * listed gap is read back, and one past the first {@value #MAX_PROMPTED_GAPS} stays listed without
 * being put to the call, so it is asked about once gaps ahead of it leave.
 *
 * <p>This class also keeps a {@code Linked issue #N} entry to the issues actually linked: a number
 * the pull request does not link is rewritten to the linked one (#923, where a pull request linked
 * to #114 was reported against "#1").
 */
final class DescriptionGapCarryover {

  private DescriptionGapCarryover() {}

  /** Carried gaps put to the summary call, at most; the rest are carried without being asked. */
  static final int MAX_PROMPTED_GAPS = 10;

  /** Characters of one carried gap in the summary call's prompt. */
  static final int MAX_PROMPT_GAP_CHARS = 400;

  /** The label a carried gap gets in the prompt, followed by its 1-based position. */
  static final String LABEL_PREFIX = "G";

  /**
   * A linked-issue gap as the prompt shapes it: "Linked issue", what sits between the words and the
   * first colon (group 1), then the rest (group 2). Only issue numbers may sit before the colon
   * ({@link #isIssueNumberList}), so a description gap that merely starts with the words is not
   * one. Its blank runs and the run before the colon are possessive: nothing they gave back could
   * let the rest match.
   */
  private static final Pattern LINKED_ISSUE_GAP =
      Pattern.compile("(?is)^\\s*+linked\\s++issues?+([^:]*+):(.*)$");

  /** What joins two issue numbers of a linked-issue gap: "#113, #114", "#113 or #114". */
  private static final Pattern ISSUE_NUMBER_SEPARATOR = Pattern.compile("(?i)[,/]|or|and");

  /** One issue number of a linked-issue gap, with the blanks around it. */
  private static final Pattern ISSUE_NUMBER_ITEM = Pattern.compile("\\s*+#?+\\d++\\s*+");

  /** Blanks only, as {@code \s} reads them. */
  private static final Pattern BLANKS = Pattern.compile("\\s*+");

  /** Issue numbers a linked-issue gap may name before its colon, at most. */
  private static final int MAX_NAMED_ISSUES = 10;

  private static final Pattern ISSUE_NUMBER = Pattern.compile("\\d+");

  /**
   * An addressed-gap entry naming its gap by label: "G2", "[G2]", "G2: the doc now covers it". The
   * blanks are matched possessively, so a long run of them is read once.
   */
  static final Pattern LABEL_REFERENCE = Pattern.compile("(?i)^\\s*+\\[?+\\s*+g\\s*+(\\d{1,3})\\b");

  /** Separators the prompt's "criterion — evidence" shape uses between its two halves. */
  private static final Pattern CRITERION_END = Pattern.compile("\\s[—–]\\s|\\s-\\s");

  private static final Pattern NON_ALPHANUMERIC = Pattern.compile("[^a-z0-9]+");

  /** Opens the hidden line of the summary comment that fingerprints the PR text it judged. */
  static final String PR_TEXT_MARKER_PREFIX = "<!-- thrillhousebot:pr-text=";

  private static final String MARKER_SUFFIX = " -->";

  /** Hex digits of the PR text's SHA-256 the marker keeps: enough to tell an edit apart. */
  private static final int FINGERPRINT_HEX_DIGITS = 16;

  /**
   * The gaps carried into one round and the linked-issue section they are checked against.
   *
   * @param gaps the previous round's listed gaps still linked, oldest listing order
   * @param linkedIssues the unfenced linked-issue section of this round, {@code ""} when none, with
   *     the keys of every issue the pull request links, read or not (#1846)
   * @param prText the PR title and description the summary call read, unfenced; {@code null} when
   *     not known, which turns the {@link DescriptionGapScreen} off
   * @param headUnchanged whether this round reviews the head the previous round reviewed
   * @param previousPrText the {@linkplain #fingerprint fingerprint} of the PR text the round that
   *     listed {@code gaps} judged, {@code null} when its summary comment carries none (posted
   *     before #1064), which reads as unchanged
   * @param language the review's language, in which the gaps are held to the linked issue
   */
  record Carry(
      List<String> gaps,
      TicketContextResolver.LinkedIssues linkedIssues,
      String prText,
      boolean headUnchanged,
      String previousPrText,
      String language) {

    static final Carry NONE = new Carry(List.of(), "");

    Carry {
      gaps = List.copyOf(gaps);
      linkedIssues = linkedIssues == null ? TicketContextResolver.LinkedIssues.NONE : linkedIssues;
      language = language == null ? ReviewLanguage.ENGLISH : language;
    }

    /** A carry whose listing round's PR text fingerprint is known, in English. */
    Carry(
        List<String> gaps,
        TicketContextResolver.LinkedIssues linkedIssues,
        String prText,
        boolean headUnchanged,
        String previousPrText) {
      this(gaps, linkedIssues, prText, headUnchanged, previousPrText, ReviewLanguage.ENGLISH);
    }

    /**
     * This carry with its gaps held to the linked issue in the review's {@code language} (#1653).
     */
    Carry inLanguage(String language) {
      return new Carry(gaps, linkedIssues, prText, headUnchanged, previousPrText, language);
    }

    /** A carry with no PR text to screen against, on a head that moved. */
    Carry(List<String> gaps, String linkedIssues) {
      this(gaps, linkedIssues, null, false);
    }

    /**
     * A carry whose listing round's PR text is not known, on a round where every linked issue was
     * read.
     */
    Carry(List<String> gaps, String linkedIssues, String prText, boolean headUnchanged) {
      this(
          gaps,
          TicketContextResolver.LinkedIssues.allRead(linkedIssues),
          prText,
          headUnchanged,
          null);
    }

    /**
     * Whether the PR text is known on both rounds and differs: the author edited the title or
     * description since the round that listed the carried gaps.
     */
    boolean prTextChanged() {
      return prText != null
          && previousPrText != null
          && !previousPrText.equals(fingerprint(prText));
    }

    /**
     * The carried gaps put to the summary call and merged with its answer: every one, or only the
     * linked-issue gaps once the PR text changed (#1196). A description gap judged against the
     * earlier text is then left to the call to find again in the new one.
     */
    List<String> asked() {
      return prTextChanged()
          ? gaps.stream().filter(gap -> linkedIssueGap(gap) != null).toList()
          : gaps;
    }

    /**
     * The summary-call guidance asking which carried gaps are now resolved, with the {@link #asked}
     * gaps fenced and labelled; {@code ""} when none is asked about, so the call sees no request
     * without data.
     */
    String promptSection() {
      var gaps = asked();
      if (gaps.isEmpty()) {
        return "";
      }
      var list = new StringBuilder();
      for (var i = 0; i < Math.min(gaps.size(), MAX_PROMPTED_GAPS); i++) {
        list.append(LABEL_PREFIX)
            .append(i + 1)
            .append(": ")
            .append(
                CiFailureContextResolver.clip(
                    MarkdownSafe.oneLine(gaps.get(i)), MAX_PROMPT_GAP_CHARS))
            .append('\n');
      }
      return PrReviewPrompts.CARRIED_GAPS_REQUEST
          + "\n\n"
          + PromptTemplateEscaper.fence(list.toString().strip());
    }

    /**
     * The summary this round renders and persists: the call's own gaps, their linked-issue numbers
     * checked, followed by every {@link #asked} gap the call neither resolved nor reported again. A
     * {@code null} summary (a degraded round, no summary call answer) keeps every carried gap in a
     * summary of its own, an edited description's included, so a round that could not re-check them
     * does not erase them either; with nothing carried it stays {@code null}, the counts-only
     * shape.
     */
    ReviewResponse.Summary apply(ReviewResponse.Summary summary) {
      if (summary == null) {
        var kept = screened(gaps);
        return kept.isEmpty()
            ? null
            : ReviewResponse.Summary.builder().descriptionGaps(kept).build();
      }
      // The call saw the first carried gaps as G1…Gk, so in its own gaps a G<n> up to k is one of
      // them even when words follow it (#974), short of a name such as "G1 GC" or "G1-specific";
      // the summary's context-free strip cannot know which labels were issued.
      var asked = asked();
      if (asked.size() < gaps.size()) {
        Log.infof(
            "The PR text changed since the previous round; left %d carried description gap(s) for"
                + " the summary call to judge against the new text",
            gaps.size() - asked.size());
      }
      var issued = Math.min(asked.size(), MAX_PROMPTED_GAPS);
      var current =
          screened(
              withLinkedIssueNumbers(
                  DescriptionGapLabels.stripIssued(summary.descriptionGaps(), issued),
                  linkedIssues.section()));
      var merged = screened(merge(current, asked, resolutions(summary.addressedGaps())));
      // Nothing to change leaves the call's own summary as it came.
      return merged.equals(summary.descriptionGaps()) && summary.addressedGaps().isEmpty()
          ? summary
          : summary.withDescriptionGaps(merged);
    }

    /**
     * {@code list} held to the linked issue ({@link LinkedIssueCitations#screenGaps}) less the gaps
     * that say there is no gap ({@link DescriptionGapScreen#concedesNoGap}, #1146), assert nothing
     * ({@link DescriptionGapScreen#assertsNothing}, #1146) or only guess ({@link
     * DescriptionGapScreen#speculative}, #1127), then through the {@link DescriptionGapScreen},
     * less the omission gaps an edited PR text now covers; only held to the issue and rid of
     * concessions and guesses with no PR text known. A {@code Linked issue} gap naming an issue
     * that is linked but was not read this round is not held to the issue, whose text is not there
     * to hold it to (#1846).
     */
    private List<String> screened(List<String> list) {
      var section = linkedIssues.section();
      var claimed = Objects.requireNonNullElse(prText, "") + "\n" + section;
      var held =
          list.stream()
              .flatMap(gap -> heldToIssue(gap, section))
              .filter(gap -> !DescriptionGapScreen.concedesNoGap(gap))
              .filter(gap -> !DescriptionGapScreen.assertsNothing(gap))
              .filter(gap -> !DescriptionGapScreen.speculative(gap, claimed))
              .toList();
      if (prText == null) {
        return held;
      }
      var cited =
          DescriptionGapScreen.screen(
              held.stream().filter(gap -> !namesUnreadIssue(gap)).toList(), prText, section);
      var kept = held.stream().filter(gap -> namesUnreadIssue(gap) || cited.contains(gap)).toList();
      if (!prTextChanged()) {
        return kept;
      }
      var source = DescriptionGapScreen.normalize(prText);
      var open =
          kept.stream().filter(gap -> !DescriptionGapScreen.omissionCovered(gap, source)).toList();
      return open.size() == kept.size() ? kept : open;
    }

    /** {@code gap} held to the linked issue it names, or as it is when that issue was not read. */
    private Stream<String> heldToIssue(String gap, String section) {
      return namesUnreadIssue(gap)
          ? Stream.of(gap)
          : LinkedIssueCitations.screenGaps(List.of(gap), section, language).stream();
    }

    /**
     * Whether {@code gap} is a {@code Linked issue} gap naming an issue the pull request links but
     * that was not read this round, whose text cannot be checked.
     */
    private boolean namesUnreadIssue(String gap) {
      return linkedIssueGap(gap) != null
          && keyOf(gap).issues().stream().anyMatch(linkedIssues::unread);
    }

    /**
     * The call's {@code addressed_gaps}, or none on the head the previous round reviewed (#964).
     * The call does not see the diff, and on that head the code has not changed, so nothing it can
     * read shows a carried gap resolved: on one such head a {@code /review} dropped a still-open
     * acceptance criterion because a test file's name suggested it was covered. A gap whose quoted
     * claim the author has since taken out of the description still leaves, through the screen, and
     * one whose issue is no longer linked leaves through {@link #stillLinked}. An edited
     * description changes nothing here: its description gaps are not asked about ({@link #asked}),
     * and the linked-issue gaps that are can only be settled by the code.
     */
    private List<String> resolutions(List<String> addressed) {
      if (!headUnchanged || addressed.isEmpty()) {
        return addressed;
      }
      Log.infof(
          "Kept the carried description gaps on the head the previous round reviewed; ignored %d"
              + " addressed-gap entry(ies) from the summary call",
          addressed.size());
      return List.of();
    }
  }

  /**
   * The carry for a round: the gaps the bot's latest summary comment on the conversation lists,
   * less the linked-issue gaps whose issue this round's linked set no longer holds.
   */
  static Carry of(
      List<GitHubCommentClient.IssueComment> conversation,
      BotIdentity botIdentity,
      String linkedIssues) {
    return of(conversation, botIdentity, linkedIssues, null, false);
  }

  /**
   * The carry for a round, screened against {@code prText} (the PR title and description the
   * summary call reads, unfenced; {@code null} for no screen) and holding its gaps when {@code
   * headUnchanged}.
   */
  static Carry of(
      List<GitHubCommentClient.IssueComment> conversation,
      BotIdentity botIdentity,
      String linkedIssues,
      String prText,
      boolean headUnchanged) {
    return of(conversation, botIdentity, linkedIssues, prText, headUnchanged, List.of());
  }

  /**
   * The carry for a round where every issue the pull request links was read, less the linked-issue
   * gaps whose criterion an earlier round recorded and the issue no longer lists.
   */
  static Carry of(
      List<GitHubCommentClient.IssueComment> conversation,
      BotIdentity botIdentity,
      String linkedIssues,
      String prText,
      boolean headUnchanged,
      List<ReviewResponse> earlierRounds) {
    return of(
        conversation,
        botIdentity,
        TicketContextResolver.LinkedIssues.allRead(linkedIssues),
        prText,
        headUnchanged,
        earlierRounds);
  }

  /**
   * The carry for a round, less the linked-issue gaps whose issue the pull request no longer links
   * ({@link #stillLinked}) and those whose criterion an earlier round recorded and the issue no
   * longer lists ({@link #stillListed}). {@code earlierRounds} are the stored rounds of the pull
   * request; none means no gap is shown gone, so none leaves on that account.
   */
  static Carry of(
      List<GitHubCommentClient.IssueComment> conversation,
      BotIdentity botIdentity,
      TicketContextResolver.LinkedIssues linkedIssues,
      String prText,
      boolean headUnchanged,
      List<ReviewResponse> earlierRounds) {
    var summaryComment = previousSummary(conversation, botIdentity);
    var previous = summaryComment == null ? List.<String>of() : listedGaps(summaryComment);
    if (previous.isEmpty()) {
      return new Carry(List.of(), linkedIssues, prText, headUnchanged, null);
    }
    var section = linkedIssues.section();
    var linked = stillLinked(previous, linkedIssues);
    return new Carry(
        stillListed(linked, section, LinkedIssueRecords.recordedCriteria(earlierRounds)),
        linkedIssues,
        prText,
        headUnchanged,
        markedFingerprint(summaryComment));
  }

  /** The gaps the newest bot-authored summary comment lists; empty when there is none. */
  static List<String> previousGaps(
      List<GitHubCommentClient.IssueComment> conversation, BotIdentity botIdentity) {
    var body = previousSummary(conversation, botIdentity);
    return body == null ? List.of() : listedGaps(body);
  }

  /**
   * The findings the "Reported as a finding" bullets of the newest bot-authored summary comment's
   * Description vs. Implementation section name, as rendered after the lead-in ({@link
   * PrSummaryGenerator#findingReference}); empty when there is none (#1074).
   */
  static Set<String> previousFindingReferences(
      List<GitHubCommentClient.IssueComment> conversation, BotIdentity botIdentity) {
    var body = previousSummary(conversation, botIdentity);
    if (body == null) {
      return Set.of();
    }
    var lines = body.split("\n", -1);
    var references = new HashSet<String>();
    for (var i = gapsHeadingLine(lines) + 1; i > 0 && i < lines.length; i++) {
      var line = lines[i].strip();
      if (endsGapsSection(line)) {
        break;
      }
      namedFinding(line).ifPresent(references::add);
    }
    return references;
  }

  /** What a stripped line names when it is a finding's own bullet, marked or in English. */
  private static Optional<String> namedFinding(String line) {
    var length = ReadBackMarkers.GAP_FINDING.length();
    var open = line.indexOf(ReadBackMarkers.GAP_FINDING);
    if (line.startsWith("- ")
        && line.endsWith(ReadBackMarkers.GAP_FINDING)
        && open < line.length() - length) {
      return Optional.of(line.substring(open + length, line.length() - length));
    }
    var english = "- " + PrSummaryGenerator.GAP_FINDING_PREFIX;
    return line.startsWith(english)
        ? Optional.of(line.substring(english.length()))
        : Optional.empty();
  }

  /** The body of the newest bot-authored summary comment; {@code null} when there is none. */
  private static String previousSummary(
      List<GitHubCommentClient.IssueComment> conversation, BotIdentity botIdentity) {
    for (var i = conversation.size() - 1; i >= 0; i--) {
      var comment = conversation.get(i);
      var user = comment.user();
      if (user != null
          && botIdentity.matches(user.login())
          && ReviewContextLoader.isBotSummaryComment(comment.body())) {
        return comment.body();
      }
    }
    return null;
  }

  /**
   * The hidden line the summary comment carries to record the PR text its gaps were judged against
   * (#1064), so the next round on the same head can tell a description edit from a re-read.
   */
  static String prTextMarker(String prText) {
    return PR_TEXT_MARKER_PREFIX + fingerprint(prText) + MARKER_SUFFIX;
  }

  /**
   * The PR text's fingerprint: hex digits of a SHA-256 over its {@linkplain
   * DescriptionGapScreen#normalize normalised} words, so an edit to whitespace or punctuation alone
   * is not a change. The text is public on the pull request; the hash only keeps the marker short.
   */
  static String fingerprint(String prText) {
    return fingerprint("SHA-256", prText);
  }

  /** As {@link #fingerprint(String)}; the algorithm is a parameter for tests. */
  static String fingerprint(String algorithm, String prText) {
    try {
      var digest =
          MessageDigest.getInstance(algorithm)
              .digest(DescriptionGapScreen.normalize(prText).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest).substring(0, FINGERPRINT_HEX_DIGITS);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(algorithm + " is not available", e);
    }
  }

  /**
   * The fingerprint a summary comment's marker line holds; {@code null} without one. The line is
   * one of those the comment opens with ({@link ReadBackMarkers#header}).
   */
  static String markedFingerprint(String body) {
    return ReadBackMarkers.header(body).stream()
        .filter(line -> line.startsWith(PR_TEXT_MARKER_PREFIX) && line.endsWith(MARKER_SUFFIX))
        .map(
            line ->
                line.substring(
                    PR_TEXT_MARKER_PREFIX.length(), line.length() - MARKER_SUFFIX.length()))
        .findFirst()
        .orElse(null);
  }

  /**
   * The bullets of a rendered summary's Description vs. Implementation section, all of them: a gap
   * cut here would leave the section with no reason given, the failure this class exists for. The
   * section is bounded by the comment it sits in. The intro line and the all-reported-as-findings
   * line of older summaries are not bullets, so a section that listed nothing carries nothing; a
   * bullet naming a finding ({@link PrSummaryGenerator#GAP_FINDING_PREFIX}) is not a gap either,
   * since the finding it names stays listed for as long as it is open. A line after a bullet that
   * is neither a bullet, a blank nor a heading continues it (a gap rendered before bullets were
   * flattened to one line).
   */
  static List<String> listedGaps(String body) {
    var gaps = new ArrayList<String>();
    var lines = body.split("\n", -1);
    var heading = gapsHeadingLine(lines);
    if (heading < 0) {
      return List.of();
    }
    StringBuilder open = null;
    for (var i = heading + 1; i < lines.length; i++) {
      var line = lines[i].strip();
      if (endsGapsSection(line)) {
        break;
      }
      if (line.startsWith("- ")) {
        addGap(gaps, open);
        var bullet = line.substring(2).strip();
        // A bullet naming a finding is that finding's, carried by the finding itself (#964), and
        // so is a criterion line pointing at one (#1093). The line of a criterion's record is
        // rebuilt from the stored verdicts, never carried.
        open =
            ReadBackMarkers.namesFinding(bullet)
                    || bullet.endsWith(ReadBackMarkers.GAP_CRITERION_RECORD)
                    || bullet.startsWith(PrSummaryGenerator.GAP_FINDING_PREFIX)
                    || LinkedIssueCriteria.pointsAtFinding(bullet)
                ? null
                : new StringBuilder(bullet);
      } else if (line.isEmpty()) {
        addGap(gaps, open);
        open = null;
      } else if (open != null) {
        open.append(' ').append(line);
      }
    }
    addGap(gaps, open);
    // A summary posted before #970 may list a gap as "G1: …" or a bare "G1"; read it back as the
    // gap itself, so it is labelled once in the prompt and keys like the fresh wording of it.
    return DescriptionGapLabels.stripAll(gaps);
  }

  private static void addGap(List<String> gaps, StringBuilder gap) {
    // A bullet always opens with text: "- " is stripped off a line that has more after it. It is
    // read back as the model wrote it, without the guards its rendering added, so a carried gap
    // compares equal to the same gap stated again.
    if (gap != null) {
      gaps.add(MarkdownSafe.unguarded(gap.toString()));
    }
  }

  /**
   * The line holding the Description vs. Implementation heading, or -1 without one: the line under
   * its {@linkplain ReadBackMarkers#GAPS marker}, or the English heading of a summary posted before
   * the marker existed. Neither counts inside a fenced block, where the summary quotes text.
   */
  private static int gapsHeadingLine(String[] lines) {
    var code = PostedFences.inCode(Arrays.asList(lines));
    var marker = lineEqualTo(lines, code, ReadBackMarkers.GAPS);
    return marker >= 0 ? marker + 1 : lineEqualTo(lines, code, PrSummaryGenerator.GAPS_HEADING);
  }

  /** The first line outside a fenced block that is {@code wanted}, or -1. */
  private static int lineEqualTo(String[] lines, BitSet code, String wanted) {
    return IntStream.range(0, lines.length)
        .filter(i -> !code.get(i) && lines[i].strip().equals(wanted))
        .findFirst()
        .orElse(-1);
  }

  /** Whether a stripped line after the heading starts the next section or the comment's footer. */
  private static boolean endsGapsSection(String line) {
    return line.startsWith("#") || line.startsWith("---") || line.startsWith("<");
  }

  /**
   * The gaps whose linked issue is still linked. A description gap names no issue and always stays;
   * so does every gap when no linked issue was read this round. A gap leaves only when the pull
   * request links none of the issues it names: one whose issue is linked but could not be read this
   * round stays, and so does every gap when the linked set is not known (#1846), since a gap kept
   * too long is seen and answered while one dropped early hides an open requirement.
   */
  static List<String> stillLinked(List<String> gaps, TicketContextResolver.LinkedIssues linked) {
    if (TicketContextResolver.linkedKeys(linked.section()).isEmpty()) {
      return gaps;
    }
    return gaps.stream()
        .filter(
            gap -> {
              var issues = keyOf(gap).issues();
              return issues.isEmpty() || !linked.linksNoneOf(issues);
            })
        .toList();
  }

  /**
   * {@code gaps} less the {@code Linked issue #N:} gaps whose criterion the issue no longer lists
   * (#1781), as a criterion's record line leaves with it. A gap leaves only when that is shown, and
   * stays in every other case, since a gap kept too long is seen and answered while one dropped
   * early hides an open requirement:
   *
   * <ul>
   *   <li>it names one issue, or none and one issue is read, and that issue's section is read now
   *       and lists criteria;
   *   <li>the section is whole: no "(N more not shown)" line, and no truncation note anywhere in
   *       the linked-issue text, which cuts from its end;
   *   <li>the gap states a criterion {@code recorded} holds for that issue, which an earlier round
   *       judged, and states none the section lists now.
   * </ul>
   *
   * <p>A gap worded in the model's own words, one taken from the issue's body, one on a criterion
   * that was never judged, or one in another language than the issue states no recorded criterion
   * and stays.
   *
   * <p>The test is textual, so a criterion the issue rewords to share too few words with the gap
   * counts as no longer listed and its carried gap leaves. The round's own summary call reads the
   * reworded list and judges the new wording afresh.
   */
  static List<String> stillListed(
      List<String> gaps, String linkedIssues, Map<String, List<String>> recorded) {
    var keys = TicketContextResolver.linkedKeys(linkedIssues);
    if (keys.isEmpty()
        || recorded.isEmpty()
        || linkedIssues.contains(TicketContextResolver.TRUNCATION_NOTE)) {
      return gaps;
    }
    return gaps.stream().filter(gap -> !removed(gap, keys, linkedIssues, recorded)).toList();
  }

  private static boolean removed(
      String gap, List<String> keys, String linkedIssues, Map<String, List<String>> recorded) {
    var linked = linkedIssueGap(gap);
    var issue = linked == null ? null : issueOf(keyOf(gap).issues(), keys);
    if (issue == null) {
      return false;
    }
    var section = issueSection(issue, linkedIssues);
    var listed = LinkedIssueCriteria.criteria(section);
    var stated = linked.group(2);
    if (listed.isEmpty()
        || LinkedIssueCriteria.showsFewerThanListed(section)
        || statesOneOf(stated, listed) >= 0) {
      return false;
    }
    return statesOneOf(stated, recorded.getOrDefault(issue, List.of())) >= 0;
  }

  /** The one issue a gap is about: the one it names, or the only one read when it names none. */
  private static String issueOf(Set<String> named, List<String> keys) {
    if (named.isEmpty()) {
      return keys.size() == 1 ? keys.getFirst() : null;
    }
    return named.size() == 1 && keys.contains(named.iterator().next())
        ? named.iterator().next()
        : null;
  }

  /** The index of the criterion {@code stated} says, or -1 when it says none of them. */
  private static int statesOneOf(String stated, List<String> criteria) {
    var at = CriterionText.ofGap(stated, criteria);
    return at >= 0 ? at : LinkedIssueCriteria.sharedHalf(criterionOf(stated), criteria);
  }

  /**
   * {@code gaps} less every gap that restates a finding this round resolved (#1387). On #1342 a gap
   * carried the claim of a finding the author had fixed, and the summary refreshed on the fixing
   * round still listed it beside the resolved thread. A gap restates a finding on the arms the
   * summary collapses a gap onto an open finding with ({@link SummarySurfaceDeduplicator}), unless
   * the two name different identifiers ({@link DefectIdentity#namesDifferentIdentifiers}), the veto
   * the counts apply to two findings about different keys (#1383). The next round carries only what
   * is rendered, so a gap dropped here is not carried either.
   */
  static List<String> withoutResolved(List<String> gaps, List<ReviewResponse.Finding> resolved) {
    if (gaps.isEmpty() || resolved.isEmpty()) {
      return gaps;
    }
    var claims =
        resolved.stream()
            .map(
                finding ->
                    new ResolvedClaim(
                        finding.title(),
                        SummarySurfaceDeduplicator.claimsOf(
                            List.of(Finding.fromAiResponse(finding)))))
            .toList();
    var kept =
        gaps.stream()
            .filter(gap -> claims.stream().noneMatch(claim -> claim.restatedBy(gap)))
            .toList();
    if (kept.size() == gaps.size()) {
      return gaps;
    }
    Log.infof(
        "Left out %d Description vs. Implementation gap(s) restating a finding this round resolved",
        gaps.size() - kept.size());
    return kept;
  }

  /** One resolved finding's title and claims, built once for every gap weighed against it. */
  private record ResolvedClaim(String title, List<SummarySurfaceDeduplicator.Claim> claims) {
    boolean restatedBy(String gap) {
      return SummarySurfaceDeduplicator.restatesAny(gap, claims)
          && !DefectIdentity.namesDifferentIdentifiers(gap, title);
    }
  }

  /**
   * What makes two gaps the same gap across rounds: the linked issues it names (none for a
   * description gap) and the criterion it states, normalised to lowercase alphanumeric words. For a
   * {@code Linked issue #N: <criterion> — <evidence>} gap the criterion is the text before the
   * dash, so a round that restates the evidence differently still names the same gap; any other gap
   * is its whole text.
   */
  record GapKey(Set<String> issues, String criterion) {
    GapKey {
      issues = Set.copyOf(issues);
    }
  }

  static GapKey keyOf(String gap) {
    var linked = linkedIssueGap(gap);
    if (linked == null) {
      return new GapKey(Set.of(), normalize(gap));
    }
    var issues = issuesNamed(linked.group(1));
    return new GapKey(issues, normalize(criterionOf(linked.group(2))));
  }

  /**
   * {@code gap} matched as a linked-issue gap ({@link #LINKED_ISSUE_GAP}): group 1 the issue
   * numbers with what joins them, blank when none, and group 2 the text after the colon; {@code
   * null} when it is not one.
   */
  static Matcher linkedIssueGap(String gap) {
    var linked = LINKED_ISSUE_GAP.matcher(gap);
    return linked.matches() && isIssueNumberList(linked.group(1)) ? linked : null;
  }

  /**
   * Whether {@code text} is blank, or one to {@value #MAX_NAMED_ISSUES} issue numbers ({@code 113}
   * or {@code #113}) joined by a comma, a slash, "or" or "and", with blanks anywhere between them.
   */
  private static boolean isIssueNumberList(String text) {
    if (BLANKS.matcher(text).matches()) {
      return true;
    }
    var items = ISSUE_NUMBER_SEPARATOR.split(text, -1);
    return items.length <= MAX_NAMED_ISSUES
        && Arrays.stream(items).allMatch(item -> ISSUE_NUMBER_ITEM.matcher(item).matches());
  }

  /** The criterion half of a linked-issue gap's text after the colon: up to the dash, if any. */
  static String criterionOf(String rest) {
    var end = CRITERION_END.matcher(rest);
    return end.find() ? rest.substring(0, end.start()) : rest;
  }

  /** The issue keys ({@code "#114"}) a linked-issue gap's number group names, in order. */
  static Set<String> issuesNamed(String numberGroup) {
    var issues = new TreeSet<String>();
    if (numberGroup != null) {
      var numbers = ISSUE_NUMBER.matcher(numberGroup);
      while (numbers.find()) {
        issues.add("#" + numbers.group());
      }
    }
    return issues;
  }

  private static String normalize(String text) {
    return NON_ALPHANUMERIC.matcher(text.toLowerCase(Locale.ROOT)).replaceAll(" ").strip();
  }

  /**
   * {@code current} followed by every carried gap that is neither addressed nor the same gap as one
   * of {@code current}. Rewording that the key does not catch is left to the renderer, whose
   * deduplicator collapses a gap restating an earlier one (#588); {@code current} comes first, so
   * the fresh wording is the one kept.
   */
  static List<String> merge(List<String> current, List<String> carried, List<String> addressed) {
    var resolved = addressedPositions(addressed, carried);
    var reported = new HashSet<GapKey>();
    current.forEach(gap -> reported.add(keyOf(gap)));
    var merged = new ArrayList<>(current);
    for (var i = 0; i < carried.size(); i++) {
      var gap = carried.get(i);
      if (!resolved.contains(i) && !reported.contains(keyOf(gap))) {
        merged.add(gap);
      }
    }
    return merged;
  }

  /**
   * The 0-based positions in {@code carried} that {@code addressed} resolves: by label ({@code
   * G<n>}), or, for an entry that copied a gap instead of its label, by that gap's key. An entry
   * that names nothing carried resolves nothing.
   */
  static Set<Integer> addressedPositions(List<String> addressed, List<String> carried) {
    var positions = new HashSet<Integer>();
    for (var entry : addressed) {
      var label = LABEL_REFERENCE.matcher(entry);
      if (label.find()) {
        var position = Integer.parseInt(label.group(1)) - 1;
        if (position >= 0 && position < Math.min(carried.size(), MAX_PROMPTED_GAPS)) {
          positions.add(position);
        }
        continue;
      }
      var key = keyOf(entry);
      for (var i = 0; i < carried.size(); i++) {
        if (keyOf(carried.get(i)).equals(key)) {
          positions.add(i);
        }
      }
    }
    return positions;
  }

  /**
   * {@code gaps} with every {@code Linked issue} entry naming an issue the pull request is linked
   * to. An entry already naming a linked issue is left alone; any other one — a number the pull
   * request does not link, such as a count or list position the model echoed, or no number at all —
   * is rewritten to the only linked issue, or with several to the one whose section shares most
   * words with the entry's criterion, or to all of them when none stands out. With no linked-issue
   * section this round the entries are left as the model wrote them: there is no set to check.
   */
  static List<String> withLinkedIssueNumbers(List<String> gaps, String linkedIssues) {
    var keys = TicketContextResolver.linkedKeys(linkedIssues);
    if (keys.isEmpty()) {
      return gaps;
    }
    return gaps.stream().map(gap -> withLinkedIssueNumber(gap, keys, linkedIssues)).toList();
  }

  private static String withLinkedIssueNumber(String gap, List<String> keys, String linkedIssues) {
    var linked = linkedIssueGap(gap);
    if (linked == null) {
      return gap;
    }
    var named = issuesNamed(linked.group(1));
    if (!named.isEmpty() && keys.containsAll(named)) {
      return gap;
    }
    var key =
        keys.size() == 1
            ? keys.getFirst()
            : closestIssue(criterionOf(linked.group(2)), keys, linkedIssues);
    return "Linked issue " + key + ":" + linked.group(2);
  }

  /**
   * The linked issue whose part of the section shares the most content words with {@code
   * criterion}; when several share that most, all of those joined with "or" (every key, when none
   * shares any). An issue scoring below the leaders is never named.
   */
  private static String closestIssue(String criterion, List<String> keys, String linkedIssues) {
    var words = SummarySurfaceDeduplicator.claim(criterion).wordSet();
    var leaders = new ArrayList<String>();
    var bestScore = -1L;
    for (var key : keys) {
      var issueWords = SummarySurfaceDeduplicator.claim(issueSection(key, linkedIssues)).wordSet();
      var score = words.stream().filter(issueWords::contains).count();
      if (score > bestScore) {
        leaders.clear();
        bestScore = score;
      }
      if (score == bestScore) {
        leaders.add(key);
      }
    }
    return String.join(" or ", leaders);
  }

  /** The part of the linked-issue section under {@code key}'s own heading; "" when absent. */
  static String issueSection(String key, String linkedIssues) {
    // The key must end the heading's key: a titled heading goes on with ':', an untitled one ends
    // the line. A bare prefix search would take "#12" to "#123: …".
    var heading =
        Pattern.compile(
                "\n" + Pattern.quote(TicketContextResolver.ISSUE_HEADING + key) + "(?=[:\n]|$)")
            .matcher(linkedIssues);
    if (!heading.find()) {
      return "";
    }
    var start = heading.start();
    var end = linkedIssues.indexOf("\n" + TicketContextResolver.ISSUE_HEADING, start + 1);
    return linkedIssues.substring(start, end < 0 ? linkedIssues.length() : end);
  }
}
