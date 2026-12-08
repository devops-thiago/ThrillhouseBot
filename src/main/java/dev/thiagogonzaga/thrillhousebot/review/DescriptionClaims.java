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

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * Whether the PR text still holds the passages a finding about it quotes (#1701). Such a finding
 * reports a mismatch between the change and what the PR description says, and sits on the line of
 * code the description disagrees with, but its author fixes it by editing the description. Its file
 * then stays unchanged, so the content check ({@link ModelStatusScreen}) held the model's {@code
 * resolved} for good, and only a decline closed it (#1647).
 *
 * <p>A finding is read here only when its title or description reports a mismatch with the
 * description ({@link PrSummaryGenerator#reportsDescriptionMismatch}) and quotes at least one
 * passage it attributes to the PR text ({@link DescriptionGapScreen#attributedQuotes}, the title
 * and the description each read on its own), when it suggests no code, and when it is rated below
 * high. A finding with suggested code is fixed in its file, and a high or critical one keeps the
 * content check whatever the text says. With no PR text known, no finding is read.
 *
 * <p>Nothing here closes a finding: the model must still report it resolved.
 */
final class DescriptionClaims {

  private DescriptionClaims() {}

  /**
   * Whether a finding quotes any passage from the PR text, and whether the text still holds one.
   */
  private record Quoted(boolean any, boolean held) {

    static final Quoted NONE = new Quoted(false, false);
  }

  /**
   * Whether {@code prText} holds none of the passages {@code finding} quotes from it, so a {@code
   * resolved} the model reports on it is not held to the finding's file. False for a finding that
   * is not read here.
   *
   * @param prText the PR title and description the review call was given, unfenced
   */
  static boolean withdrawn(ReviewResponse.Finding finding, String prText) {
    var quoted = quoted(finding, prText);
    return quoted.any() && !quoted.held();
  }

  /**
   * Whether {@code prText} still holds a passage {@code finding} quotes from it. False for a
   * finding that is not read here.
   *
   * @param prText the PR title and description the review call was given, unfenced
   */
  static boolean stillHeld(ReviewResponse.Finding finding, String prText) {
    return quoted(finding, prText).held();
  }

  private static Quoted quoted(ReviewResponse.Finding finding, String prText) {
    if (prText == null || prText.isBlank() || suggestsCode(finding)) {
      return Quoted.NONE;
    }
    var read = Finding.fromAiResponse(finding);
    if (read.risk() == RiskLevel.CRITICAL
        || read.risk() == RiskLevel.HIGH
        || !PrSummaryGenerator.reportsDescriptionMismatch(read)) {
      return Quoted.NONE;
    }
    var source = DescriptionGapScreen.normalize(prText);
    var quotes =
        Stream.of(finding.title(), finding.description())
            .filter(Objects::nonNull)
            .flatMap(text -> DescriptionGapScreen.attributedQuotes(text, source).stream())
            .toList();
    return new Quoted(
        !quotes.isEmpty(),
        quotes.stream().anyMatch(quote -> DescriptionGapScreen.present(quote, source)));
  }

  private static boolean suggestsCode(ReviewResponse.Finding finding) {
    return finding.suggestionNew() != null && !finding.suggestionNew().isBlank();
  }
}
