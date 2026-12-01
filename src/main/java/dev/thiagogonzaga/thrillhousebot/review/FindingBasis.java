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

import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Why each finding of one review was raised and how it was checked (#1435), from what the pipeline
 * itself established: the maintainers' scoped rules covering the file, the failing check the
 * finding cites and where that check annotated the file, the second pass's verdict and the review
 * learning that demoted it. Every value is a name, a path, an id or a fixed phrase; none is model
 * or diff prose. The one piece of maintainer text is the heading a scope's rules open with, shown
 * on one line in a code span and cut to {@value #MAX_HEADING} characters. Batches record into it
 * concurrently.
 */
final class FindingBasis implements FindingVerificationService.Outcomes {

  private static final int MAX_HEADING = 80;

  /** The deepest heading Markdown has, and the widest indentation one may have. */
  private static final int MAX_HEADING_LEVEL = 6;

  private static final int MAX_HEADING_INDENT = 3;

  /**
   * How much of a heading line is read. Its Markdown is taken off before it is cut to {@value
   * #MAX_HEADING}, so more than that is read, but never the whole of a line of any length.
   */
  private static final int MAX_HEADING_SOURCE = 4 * MAX_HEADING;

  /** A Markdown link, whose text is its first group. */
  private static final Pattern LINK = Pattern.compile("\\[([^\\]\\[]*+)]\\([^()\\s]*+\\)");

  /** A link the end of the text falls inside: its text so far is the first group. */
  private static final Pattern UNFINISHED_LINK =
      Pattern.compile("\\[([^\\]\\[]*+)(?:]\\([^()\\s]*+)?\\z");

  /**
   * Characters outside the format category that take room or none without showing: the line and
   * paragraph separators, the combining grapheme joiner and the Hangul fillers.
   */
  private static final Set<Integer> INVISIBLE =
      Set.of(0x2028, 0x2029, 0x034F, 0x3164, 0x115F, 0x1160);

  /** A run of emphasis marks that opens or closes a word; one inside a word is part of it. */
  private static final Pattern EMPHASIS = Pattern.compile("(?<!\\S)[*_]++|[*_]++(?!\\S)");

  /** Records nothing, for a caller with no review of its own to account for. */
  static final FindingBasis DISCARD = new FindingBasis(false);

  private final boolean recording;
  private final Map<FindingKey, String> verdicts = new ConcurrentHashMap<>();
  private final Map<FindingKey, Long> learnings = new ConcurrentHashMap<>();

  /** The heading of each scope's rules, read once however many findings the scope covers. */
  private final Map<String, String> headings = new ConcurrentHashMap<>();

  FindingBasis() {
    this(true);
  }

  private FindingBasis(boolean recording) {
    this.recording = recording;
  }

  @Override
  public void recordOutcome(ReviewResponse.Finding finding, String outcome) {
    var key = FindingKey.of(finding);
    if (recording && key != null) {
      verdicts.put(key, outcome);
    }
  }

  /** Notes that the review learning {@code id} shaped {@code finding}. */
  void shapedByLearning(ReviewResponse.Finding finding, long id) {
    var key = FindingKey.of(finding);
    if (recording && key != null) {
      learnings.put(key, id);
    }
  }

  /**
   * Whether the second-pass verifier recorded a verdict for {@code finding} and it does not carry
   * the unverified fail-open disclaimer.
   */
  boolean isVerified(Finding finding) {
    if (finding == null || finding.file() == null || finding.file().isBlank()) {
      return false;
    }
    var description = finding.description();
    if (description != null && description.contains(FindingVerificationService.UNVERIFIED_NOTE)) {
      return false;
    }
    return verdicts.containsKey(new FindingKey(finding.file(), finding.line(), finding.title()));
  }

  /**
   * Concise deterministic provenance tags for an inline comment's {@code <sub>} footer (#1586),
   * joined by {@code ·}, or {@code ""} when no deterministic source or grounding applies. Never
   * duplicates the unverified disclaimer already carried in the finding's description/header.
   */
  String provenance(
      Finding finding, PathScopedInstructions rules, CiFailureCitations ci, String linkedIssues) {
    if (finding == null) {
      return "";
    }
    var parts = new ArrayList<String>();
    if (SecurityScan.raisedByScan(finding.title(), finding.description())) {
      parts.add("Source: deterministic security scan");
    } else if (isVerified(finding)) {
      parts.add("Verified against diff");
    }
    if (ci != null && !ci.citedNames(finding.title(), finding.description()).isEmpty()) {
      parts.add("Grounded in failing CI check");
    }
    if (LinkedIssueCitations.citesLinkedIssue(finding, linkedIssues)) {
      parts.add("Grounded in linked issue");
    }
    if (rules != null
        && !rules.isEmpty()
        && finding.file() != null
        && rules.scopes().stream().anyMatch(scope -> scope.files().contains(finding.file()))) {
      parts.add("Path rule active (" + rules.source() + ")");
    }
    return String.join(" · ", parts);
  }

  /** The block a finding's comment carries, or blank when the review established nothing for it. */
  String render(Finding finding, PathScopedInstructions rules, CiFailureCitations ci) {
    var lines = new ArrayList<String>();
    var key = new FindingKey(finding.file(), finding.line(), finding.title());
    ruleLine(finding.file(), rules, lines);
    var cited = ci.citedNames(finding.title(), finding.description());
    if (!cited.isEmpty()) {
      var annotated = ci.annotatedLocations(finding.file(), finding.title(), finding.description());
      lines.add(
          "CI: cites "
              + String.join(", ", cited)
              + (annotated.isEmpty() ? "" : "; annotated at " + String.join(", ", annotated)));
    }
    var description = finding.description();
    if (description != null && description.contains(FindingVerificationService.UNVERIFIED_NOTE)) {
      lines.add("Verified: not screened by the second pass");
    } else if (verdicts.containsKey(key)) {
      lines.add("Verified: " + verdicts.get(key));
    }
    if (learnings.containsKey(key)) {
      lines.add("Learning: L" + learnings.get(key));
    }
    return lines.isEmpty()
        ? ""
        : lines.stream().collect(Collectors.joining("\n- ", "**Basis**\n- ", "\n"));
  }

  private void ruleLine(String file, PathScopedInstructions rules, List<String> lines) {
    if (rules == null) {
      return;
    }
    var globs =
        rules.scopes().stream()
            .filter(scope -> scope.files().contains(file))
            .map(this::scopeName)
            .collect(Collectors.joining(", "));
    if (!globs.isEmpty()) {
      lines.add(
          "Rule: the maintainers' rules scoped to "
              + globs
              + " cover this file (from `"
              + MarkdownSafe.inlineCode(rules.source())
              + "`)");
    }
  }

  /** A scope's glob, with the heading its rules stand under when they open with one (#1435). */
  private String scopeName(PathScopedInstructions.AppliedScope scope) {
    var glob = "`" + MarkdownSafe.inlineCode(scope.glob()) + "`";
    var heading = headingOf(scope.instructions());
    return heading.isEmpty() ? glob : glob + " (heading `" + heading + "`)";
  }

  /** {@link #heading}, kept per rules text by an instance that records a review. */
  private String headingOf(String instructions) {
    if (instructions == null) {
      return "";
    }
    return recording
        ? headings.computeIfAbsent(instructions, FindingBasis::heading)
        : heading(instructions);
  }

  /**
   * The text of the Markdown heading that opens {@code instructions}, made safe for a code span and
   * cut to {@value #MAX_HEADING} characters, or an empty string when the first line with text is
   * not a heading. Only a "#" heading counts, and only as the opening line: a heading further down
   * names a part of the rules, not the rules.
   */
  private static String heading(String instructions) {
    var first = instructions.lines().filter(line -> !line.isBlank()).findFirst().orElse("");
    var marks = first.indexOf('#');
    if (marks < 0
        || marks > MAX_HEADING_INDENT
        || !first.substring(0, marks).chars().allMatch(c -> c == ' ')) {
      return "";
    }
    var line = first.substring(marks);
    var cut = line.codePointCount(0, line.length()) > MAX_HEADING_SOURCE;
    var text = cut ? line.substring(0, line.offsetByCodePoints(0, MAX_HEADING_SOURCE)) : line;
    var level = 0;
    while (level < text.length() && text.charAt(level) == '#') {
      level++;
    }
    if (level > MAX_HEADING_LEVEL
        || level == text.length()
        || !Character.isWhitespace(text.charAt(level))) {
      return "";
    }
    var title = plainWords(withoutClosingMarks(text.substring(level).strip()), cut);
    return title.codePointCount(0, title.length()) > MAX_HEADING
        ? title.substring(0, title.offsetByCodePoints(0, MAX_HEADING)) + "…"
        : title;
  }

  /**
   * {@code title} as the words a reader sees: a link as its text, no emphasis marks, no code spans,
   * no format characters (the ones that reorder or hide text without showing) nor the other {@link
   * #INVISIBLE} ones, on one line. A link that {@code cut}, the end of what is read of the line,
   * fell inside is shown as the text read of it. Empty when the title was nothing but Markdown.
   */
  private static String plainWords(String title, boolean cut) {
    var visible = new StringBuilder(title.length());
    title
        .codePoints()
        .filter(c -> Character.getType(c) != Character.FORMAT && !INVISIBLE.contains(c))
        .forEach(visible::appendCodePoint);
    var whole = LINK.matcher(visible).replaceAll("$1");
    var unlinked = cut ? UNFINISHED_LINK.matcher(whole).replaceFirst("$1") : whole;
    var unmarked = EMPHASIS.matcher(MarkdownSafe.inlineCode(unlinked)).replaceAll("");
    return MarkdownSafe.inlineCode(unmarked).strip();
  }

  /** {@code title} without the run of "#" that may close a heading, which a space precedes. */
  private static String withoutClosingMarks(String title) {
    var end = title.length();
    while (end > 0 && title.charAt(end - 1) == '#') {
      end--;
    }
    var closes =
        end < title.length() && (end == 0 || Character.isWhitespace(title.charAt(end - 1)));
    return closes ? title.substring(0, end).strip() : title;
  }
}
