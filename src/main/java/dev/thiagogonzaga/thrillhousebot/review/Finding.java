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

import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;

/** A single review finding, enriched from the AI response. */
public record Finding(
    RiskLevel risk,
    Confidence confidence,
    String file,
    int line,
    String title,
    String description,
    String suggestionOld,
    String suggestionNew) {
  public Finding {
    // Prose that word-boundary patterns read: its runs of combining marks are cut (CombiningMarks),
    // whatever built the finding. The file and the suggestion stay as written.
    title = CombiningMarks.bounded(title);
    description = CombiningMarks.bounded(description);
    // Findings persisted before the confidence field existed keep their blocking semantics.
    if (confidence == null) {
      confidence = Confidence.HIGH;
    }
  }

  /** Convenience constructor for callers that predate the confidence field. */
  public Finding(
      RiskLevel risk,
      String file,
      int line,
      String title,
      String description,
      String suggestionOld,
      String suggestionNew) {
    this(risk, Confidence.HIGH, file, line, title, description, suggestionOld, suggestionNew);
  }

  public static Finding fromAiResponse(ReviewResponse.Finding ai) {
    return new Finding(
        RiskLevel.fromString(ai.risk()),
        Confidence.fromString(ai.confidence()),
        ai.file(),
        ai.line(),
        ai.title(),
        ai.description(),
        ai.suggestionOld(),
        ai.suggestionNew());
  }

  /**
   * Whether the finding has a replacement to offer. One that repeats a line with a credential on it
   * has none: the credential is redacted there (#1958), and committing it would write the redaction
   * marker into the file.
   */
  public boolean hasSuggestion() {
    return suggestionOld != null
        && !suggestionOld.isBlank()
        && suggestionNew != null
        && !suggestionNew.isBlank()
        && !RedactedAnchor.holdsMarker(suggestionNew);
  }

  /**
   * Whether this finding should open an inline review thread rather than be listed under "Things to
   * double-check", by the one severity-by-confidence table in {@link FindingPlacement} (#1077). A
   * finding with no risk is placed as a low-risk one, the level {@link RiskLevel#fromString} gives
   * a missing label.
   */
  public boolean postsInline() {
    return FindingPlacement.of(risk == null ? RiskLevel.LOW : risk, confidence)
        == FindingPlacement.INLINE;
  }
}
