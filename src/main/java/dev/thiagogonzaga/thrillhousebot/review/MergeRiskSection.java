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

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Collapsible Merge Risk and blast-radius section in the PR summary comment (#1448); on by default,
 * disabled with {@code thrillhousebot.review.merge-risk.enabled}.
 *
 * <p>Derived deterministically from the changed file paths, diff line counts, and open finding
 * counts with zero extra model calls.
 */
record MergeRiskSection(boolean enabled, int minFiles) {

  static final MergeRiskSection DISABLED = new MergeRiskSection(false, 2);

  static final int MAX_AREAS = 8;

  private static final int HIGH_RISK_MIN_AREAS = 5;
  private static final int HIGH_RISK_MULTI_AREA_LINES = 500;
  private static final int HIGH_RISK_MIN_LINES = 1000;
  private static final int MEDIUM_RISK_MIN_AREAS = 3;
  private static final int MEDIUM_RISK_MIN_LINES = 250;
  private static final int MEDIUM_RISK_MIN_FILES = 10;

  static MergeRiskSection from(ThrillhouseConfig.MergeRiskConfig config) {
    return new MergeRiskSection(config.enabled(), config.minFiles());
  }

  Optional<String> render(
      int additions,
      int deletions,
      List<PrSummaryGenerator.ChangedFile> changedFiles,
      ReviewResult open) {
    if (!enabled || changedFiles == null || changedFiles.isEmpty()) {
      return Optional.empty();
    }
    var nonRename =
        changedFiles.stream()
            .filter(f -> !f.pureRename() && f.path() != null && !f.path().isBlank())
            .toList();
    if (nonRename.isEmpty()
        || nonRename.size() < minFiles
        || nonRename.stream().allMatch(f -> isDocsFile(f.path()))) {
      return Optional.empty();
    }

    var areaCounts = new HashMap<String, Integer>();
    for (var file : nonRename) {
      areaCounts.merge(areaFor(file.path()), 1, Integer::sum);
    }
    var sortedAreas =
        areaCounts.entrySet().stream()
            .sorted(
                Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue)
                    .reversed()
                    .thenComparing(Map.Entry::getKey))
            .toList();

    var safeAdditions = Math.max(0, additions);
    var safeDeletions = Math.max(0, deletions);
    var changedLines = safeAdditions + safeDeletions;
    var level = riskLevel(open, sortedAreas.size(), changedLines, nonRename.size());

    var sb = new StringBuilder();
    sb.append("<details>\n<summary><strong>Merge Risk</strong> — ")
        .append(level)
        .append(" (")
        .append(sortedAreas.size())
        .append(sortedAreas.size() == 1 ? " area" : " areas")
        .append(")</summary>\n\n");
    sb.append("- **Affected areas:** ");
    var shown = Math.min(MAX_AREAS, sortedAreas.size());
    for (var i = 0; i < shown; i++) {
      if (i > 0) {
        sb.append(", ");
      }
      var entry = sortedAreas.get(i);
      sb.append('`')
          .append(MarkdownSafe.inlineCode(entry.getKey()))
          .append("` (")
          .append(entry.getValue())
          .append(entry.getValue() == 1 ? " file)" : " files)");
    }
    if (sortedAreas.size() > MAX_AREAS) {
      sb.append(", and ").append(sortedAreas.size() - MAX_AREAS).append(" more");
    }
    sb.append('\n');
    sb.append("- **Scope:** ")
        .append(nonRename.size())
        .append(nonRename.size() == 1 ? " non-rename file" : " non-rename files")
        .append(" (+")
        .append(safeAdditions)
        .append(" / -")
        .append(safeDeletions)
        .append(" lines)\n");
    var findingsNote = openFindingsNote(open);
    if (!findingsNote.isEmpty()) {
      sb.append("- **Open findings:** ").append(findingsNote).append('\n');
    }
    sb.append("\n</details>\n\n");
    return Optional.of(sb.toString());
  }

  static String areaFor(String path) {
    var normalized = normalizePath(path);
    var firstSlash = normalized.indexOf('/');
    if (firstSlash < 0) {
      return "(root)";
    }
    if (normalized.startsWith("src/main/") || normalized.startsWith("src/test/")) {
      var secondSlash = normalized.indexOf('/', firstSlash + 1);
      return normalized.substring(0, secondSlash);
    }
    return normalized.substring(0, firstSlash);
  }

  static boolean isDocsFile(String path) {
    var lower = normalizePath(path).toLowerCase(Locale.ROOT);
    return lower.startsWith("docs/")
        || lower.endsWith(".md")
        || lower.endsWith(".txt")
        || lower.endsWith(".adoc")
        || lower.endsWith(".rst");
  }

  static String riskLevel(ReviewResult open, int areaCount, int changedLines, int fileCount) {
    if (open.criticalCount() > 0) {
      return "🔴 Critical";
    }
    if (open.highCount() > 0
        || (areaCount >= HIGH_RISK_MIN_AREAS && changedLines >= HIGH_RISK_MULTI_AREA_LINES)
        || changedLines >= HIGH_RISK_MIN_LINES) {
      return "🟠 High";
    }
    if (open.mediumCount() > 0
        || areaCount >= MEDIUM_RISK_MIN_AREAS
        || changedLines >= MEDIUM_RISK_MIN_LINES
        || fileCount >= MEDIUM_RISK_MIN_FILES) {
      return "🟡 Medium";
    }
    return "🟢 Low";
  }

  private static String openFindingsNote(ReviewResult open) {
    var parts = new ArrayList<String>();
    if (open.criticalCount() > 0) {
      parts.add(open.criticalCount() + " critical");
    }
    if (open.highCount() > 0) {
      parts.add(open.highCount() + " high");
    }
    if (open.mediumCount() > 0) {
      parts.add(open.mediumCount() + " medium");
    }
    if (open.lowCount() > 0) {
      parts.add(open.lowCount() + " low");
    }
    return String.join(", ", parts);
  }

  private static String normalizePath(String path) {
    var p = path.replace('\\', '/');
    return p.startsWith("/") ? p.substring(1) : p;
  }
}
