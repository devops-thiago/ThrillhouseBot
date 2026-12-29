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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Collapsed "Context sources" footer appended to the PR summary comment (#1451).
 *
 * <p>Rendered strictly from deterministic pipeline facts (zero extra model calls) and sanitized so
 * no secret, credential-bearing URL, or Markdown/HTML break-out can reach the comment.
 *
 * <p>It names the CI gating mode and never the outcome: a CI completion rewrites only the sections
 * {@link CiSummarySections} marks, so an outcome written here would outlive the hold it describes.
 * The dashboard session link belongs to the line above it ({@link PrSummaryGenerator}, #1452).
 */
final class ContextSourcesFooter {

  static final String SUMMARY_HEADER = "<summary><strong>Context sources</strong></summary>";

  private ContextSourcesFooter() {}

  /**
   * Deterministic pipeline facts rendered in the footer. Nullable, negative, or empty fields are
   * omitted cleanly so partial callers only emit what they supply.
   */
  public record ContextSources(
      Boolean manualTrigger,
      Boolean dimensionRoutingEnabled,
      int activeDimensions,
      int totalDimensions,
      String modelName,
      int batchCount,
      List<String> linkedIssueKeys,
      int learningsReplayed,
      CiGatingMode ciGatingMode) {

    public ContextSources {
      linkedIssueKeys =
          linkedIssueKeys == null
              ? List.of()
              : List.copyOf(
                  linkedIssueKeys.stream()
                      .filter(k -> k != null && !k.isBlank())
                      .map(String::strip)
                      .toList());
    }

    @Override
    public List<String> linkedIssueKeys() {
      return List.copyOf(linkedIssueKeys);
    }
  }

  /** Renders the collapsed footer, or {@link Optional#empty()} when no fields are populated. */
  static Optional<String> render(ContextSources sources, ReviewResult round) {
    if (sources == null) {
      return Optional.empty();
    }
    var lines = new ArrayList<String>();
    appendReviewMode(lines, sources);
    appendModelLane(lines, sources);
    appendLinkedIssues(lines, sources.linkedIssueKeys());
    if (sources.learningsReplayed() > 0) {
      lines.add("- **Learnings replayed:** " + sources.learningsReplayed());
    }
    if (sources.ciGatingMode() != null) {
      lines.add("- **CI gating:** " + sources.ciGatingMode().name().toLowerCase(Locale.ROOT));
    }
    var truncation = truncationSummary(round);
    if (!truncation.isEmpty()) {
      lines.add("- **Truncation / caps:** " + truncation);
    }
    if (lines.isEmpty()) {
      return Optional.empty();
    }
    var sb = new StringBuilder();
    sb.append("<details>\n").append(SUMMARY_HEADER).append("\n\n");
    for (var line : lines) {
      sb.append(line).append('\n');
    }
    sb.append("\n</details>\n");
    return Optional.of(sb.toString());
  }

  private static void appendReviewMode(List<String> lines, ContextSources sources) {
    var parts = new ArrayList<String>(2);
    if (sources.manualTrigger() != null) {
      parts.add(
          Boolean.TRUE.equals(sources.manualTrigger()) ? "Manual `/review`" : "Automatic webhook");
    }
    if (sources.dimensionRoutingEnabled() != null) {
      var routing =
          Boolean.TRUE.equals(sources.dimensionRoutingEnabled())
              ? "dimension routing on"
              : "dimension routing off";
      if (sources.activeDimensions() > 0 && sources.totalDimensions() > 0) {
        routing += " (" + sources.activeDimensions() + "/" + sources.totalDimensions() + " active)";
      }
      parts.add(routing);
    }
    if (!parts.isEmpty()) {
      lines.add("- **Review mode:** " + String.join(" · ", parts));
    }
  }

  private static void appendModelLane(List<String> lines, ContextSources sources) {
    var parts = new ArrayList<String>(2);
    var safeModel = safeModelIdentifier(sources.modelName());
    if (!safeModel.isEmpty()) {
      parts.add(safeModel);
    }
    if (sources.batchCount() >= 0) {
      parts.add(sources.batchCount() + (sources.batchCount() == 1 ? " batch" : " batches"));
    }
    if (!parts.isEmpty()) {
      lines.add("- **Model lane:** " + String.join(" · ", parts));
    }
  }

  private static void appendLinkedIssues(List<String> lines, List<String> keys) {
    if (keys.isEmpty()) {
      return;
    }
    var joined = keys.stream().map(MarkdownSafe::inline).collect(Collectors.joining(", "));
    lines.add("- **Linked issues:** " + keys.size() + " (" + joined + ")");
  }

  private static String truncationSummary(ReviewResult round) {
    if (round == null) {
      return "";
    }
    var parts = new ArrayList<String>();
    var detail = round.truncation();
    switch (detail.summaryDegradation()) {
      case RESPONSE_CUT -> parts.add("summary cut at length cap");
      case SKIPPED_AT_CEILING -> parts.add("summary skipped at token spend ceiling");
      case SKIPPED_AT_CALL_CAP -> parts.add("summary skipped at AI call cap");
      case SUMMARY_FAILED -> parts.add("summary call failed");
      case NONE -> {
        /* no summary degradation */
      }
    }
    addCount(parts, detail.omittedFileNames().size(), "omitted");
    addCount(parts, detail.clippedFileNames().size(), "clipped");
    addCount(parts, detail.patchlessFileNames().size(), "patchless");
    addCount(parts, detail.spendCeilingSkippedFileNames().size(), "skipped at spend ceiling");
    addCount(parts, detail.responseCutFileNames().size(), "response cut");
    addCount(parts, detail.callFailedFileNames().size(), "call failed");
    var legacyOmitted = Math.max(0, round.omittedFiles() - detail.namedFileGaps());
    addCount(parts, legacyOmitted, "omitted without names");
    return String.join(", ", parts);
  }

  private static void addCount(List<String> parts, int count, String label) {
    if (count > 0) {
      parts.add(count + " " + label);
    }
  }

  /**
   * Sanitizes the active review model name: redacts URLs and credential-shaped strings, and
   * neutralizes Markdown/HTML break-outs via {@link MarkdownSafe#inline}.
   */
  static String safeModelIdentifier(String raw) {
    if (raw == null || raw.isBlank()) {
      return "";
    }
    var clean = MarkdownSafe.oneLine(raw);
    if (clean.contains("://") || LearningText.containsCredential(clean)) {
      return "[redacted]";
    }
    return MarkdownSafe.inline(clean);
  }
}
