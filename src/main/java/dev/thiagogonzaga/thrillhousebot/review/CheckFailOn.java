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

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Which open findings fail the {@code ThrillhouseBot Review} check run, separate from {@link
 * BlockingStrictness}, which decides when the pull request review itself requests changes (#1540).
 */
public enum CheckFailOn {
  /** Default: conclude {@code failure} only when the review state is {@code REQUEST_CHANGES}. */
  BLOCKING,

  /**
   * Conclude {@code failure} when the review is {@code REQUEST_CHANGES} or an open finding's
   * confidence-weighted grade reaches {@link RiskLevel#MEDIUM} or higher, as interpreted under
   * {@link BlockingStrictness}. An unknown risk is treated as medium-or-higher so missing evidence
   * cannot weaken the check.
   */
  MEDIUM,

  /**
   * Conclude {@code failure} when the review is {@code REQUEST_CHANGES}, any finding is open (from
   * this round or still open from earlier rounds), or an earlier unresolved status has no matching
   * finding record.
   */
  ANY;

  /** Values accepted by {@link #fromString(String)}, in ascending strictness order. */
  public static final List<String> ALLOWED = List.of("blocking", "medium", "any");

  /** Wire / config value normalized to lowercase. */
  public static String normalize(String value) {
    return value.strip().toLowerCase(Locale.ROOT);
  }

  /**
   * Parses a config string into a mode. Returns empty when the value is not one of {@link #ALLOWED}
   * (callers reject at boot or warn and fall back when read from repo config).
   */
  public static Optional<CheckFailOn> fromString(String value) {
    if (value == null || value.isBlank()) {
      return Optional.empty();
    }
    return switch (normalize(value)) {
      case "blocking" -> Optional.of(BLOCKING);
      case "medium" -> Optional.of(MEDIUM);
      case "any" -> Optional.of(ANY);
      default -> Optional.empty();
    };
  }

  String titleSuffix() {
    return switch (this) {
      case BLOCKING -> "";
      case MEDIUM -> " · failure threshold: MEDIUM or higher";
      case ANY -> " · failure threshold: any open finding";
    };
  }

  /**
   * Whether {@code result} should conclude the check run as {@code failure} under this mode. A
   * clean review with no open findings normally passes; {@link #MEDIUM} and {@link #ANY} can still
   * fail it when an earlier unresolved status has no matching finding record.
   */
  public boolean failsCheck(ReviewResult result) {
    return result != null && failsCheck(result, result.checkRunSettings().blockingStrictness());
  }

  boolean failsCheck(ReviewResult result, BlockingStrictness strictness) {
    if (result == null) {
      return false;
    }
    if (result.reviewState() == ReviewState.REQUEST_CHANGES) {
      return true;
    }
    var open = WeighedFindings.of(result, strictness);
    return switch (this) {
      case BLOCKING -> false;
      case MEDIUM ->
          hasMediumOrHigherOrUnknown(open.listed())
              || result.unresolvedPreviousCount() > result.openPreviousFindings().size();
      case ANY -> !open.listed().isEmpty() || result.unresolvedPreviousCount() > 0;
    };
  }

  private static boolean hasMediumOrHigherOrUnknown(List<Finding> findings) {
    return findings.stream()
        .anyMatch(finding -> finding.risk() == null || isMediumOrHigher(finding));
  }

  private static boolean isMediumOrHigher(Finding finding) {
    return finding.risk() == RiskLevel.CRITICAL
        || finding.risk() == RiskLevel.HIGH
        || finding.risk() == RiskLevel.MEDIUM;
  }
}
