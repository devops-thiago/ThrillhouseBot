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

import dev.thiagogonzaga.thrillhousebot.github.CommentBodyLimit;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Renders non-inline finding lists with each finding's description behind a per-finding {@code
 * <details>} disclosure (#1455). Keeps the summary line scannable (risk and sanitized title) while
 * keeping the location, the capped, {@link MarkdownSafe}-sanitized description and confidence
 * disclaimer one click away.
 *
 * <p>Balances every {@code <details>} with its closing {@code </details>} even when the enclosing
 * comment approaches {@link CommentBodyLimit#MAX_LENGTH}: any finding that would push the comment
 * past its budget is rolled into a trailing count note rather than truncated mid-tag.
 */
final class NestedFindingDetails {

  /** Maximum raw description characters kept per finding before {@link MarkdownSafe} runs. */
  static final int MAX_DESCRIPTION_CHARS = 1_500;

  /**
   * Characters reserved after the list for enclosing {@code </details>} tags and trailing sections
   * so {@link CommentBodyLimit} does not cut an open tag.
   */
  static final int TRAILING_RESERVE = 2_000;

  private static final String TRUNCATION_SUFFIX = "…";

  private static final Pattern TRAILING_SCAN_MARKER =
      Pattern.compile("\\n\\n<!-- thrillhousebot:scan-content=(?:[a-z0-9]+:)?[0-9a-f]+ -->$");

  private NestedFindingDetails() {}

  /**
   * Appends each finding in {@code findings} as a {@code <details>} block to {@code sb}, stopping
   * cleanly with a trailing count note if adding another block would exceed {@link
   * CommentBodyLimit#MAX_LENGTH} minus {@link #TRAILING_RESERVE}.
   */
  static void appendAll(
      StringBuilder sb, List<Finding> findings, Function<Finding, String> notesFor) {
    appendAll(sb, findings, notesFor, CommentBodyLimit.MAX_LENGTH - TRAILING_RESERVE);
  }

  /**
   * Testable variant with an explicit {@code maxTotalLength} budget so overflow behavior can be
   * verified without building a 64 KiB fixture.
   */
  static void appendAll(
      StringBuilder sb,
      List<Finding> findings,
      Function<Finding, String> notesFor,
      int maxTotalLength) {
    for (int i = 0; i < findings.size(); i++) {
      var block = renderFinding(findings.get(i), notesFor.apply(findings.get(i)));
      var nextNote = i + 1 < findings.size() ? trailingCountNote(findings.size() - i - 1) : "";
      if (sb.length() + block.length() + nextNote.length() > maxTotalLength) {
        var note = trailingCountNote(findings.size() - i);
        if (sb.length() + note.length() <= maxTotalLength) {
          sb.append(note);
        }
        return;
      }
      sb.append(block);
    }
  }

  private static String trailingCountNote(int remaining) {
    return "- _…and "
        + remaining
        + " more finding"
        + (remaining == 1 ? "" : "s")
        + " (omitted to fit GitHub's comment size limit)._\n";
  }

  /**
   * The part of a rendered block that names its finding whatever the line and risk are, in the form
   * a body read back has: the counterpart of {@link ReviewPublisher#listingKey} for this form.
   *
   * @param location the finding's file and the colon its line follows
   */
  static String listingKey(Finding finding, String location) {
    return ReadBack.of(titleEnd(finding) + MarkdownSafe.codeSpanStart(location));
  }

  /** From the end of the risk to the start of the location's line. */
  private static String titleEnd(Finding finding) {
    return ":</strong> " + MarkdownSafe.htmlLine(finding.title()) + "</summary>\n\n";
  }

  /**
   * One finding as a {@code <details>} block. GitHub reads the lines from {@code <details>} to the
   * next blank line as HTML, where markdown shows as written, so the {@code <summary>} holds the
   * risk and the title only and the location is a line of markdown under it.
   */
  static String renderFinding(Finding finding, String trailingNotes) {
    var sb = new StringBuilder();
    sb.append("<details>\n<summary><strong>")
        .append(finding.risk().name())
        .append(titleEnd(finding))
        .append(ClosedFindingNames.locator(finding.file(), finding.line()))
        .append("\n\n");
    var description = sanitizedDescription(finding);
    var notes = trailingNotes == null ? "" : trailingNotes.strip();
    if (!description.isEmpty()) {
      sb.append(description).append("\n\n");
    }
    if (!notes.isEmpty()) {
      sb.append(notes).append("\n\n");
    }
    sb.append("</details>\n\n");
    return sb.toString();
  }

  private static String sanitizedDescription(Finding finding) {
    if (finding.description() == null || finding.description().isBlank()) {
      return "";
    }
    var normalized = finding.description().replaceAll("\\R", "\n").strip();
    var capped = capBeforeSanitize(normalized, finding.title());
    var fenced = MarkdownSafe.fenceIndentedCode(capped).strip();
    return SecurityScan.postedDescription(finding.title(), fenced).strip();
  }

  private static String capBeforeSanitize(String text, String title) {
    if (text.length() <= MAX_DESCRIPTION_CHARS) {
      return text;
    }
    if (SecurityScan.raisedByScan(title, text)) {
      var marker = TRAILING_SCAN_MARKER.matcher(text);
      if (marker.find()) {
        var bodyLimit = Math.max(1, MAX_DESCRIPTION_CHARS - marker.group().length());
        return truncateWithEllipsis(text.substring(0, marker.start()), bodyLimit) + marker.group();
      }
    }
    return truncateWithEllipsis(text, MAX_DESCRIPTION_CHARS);
  }

  private static String truncateWithEllipsis(String text, int maxChars) {
    int keep = Math.min(text.length(), maxChars - TRUNCATION_SUFFIX.length());
    if (keep <= 0) {
      return TRUNCATION_SUFFIX;
    }
    if (Character.isHighSurrogate(text.charAt(keep - 1))) {
      keep--;
    }
    return text.substring(0, keep).stripTrailing() + TRUNCATION_SUFFIX;
  }
}
