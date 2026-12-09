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
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Whether the PR text still holds the passages a finding about it quotes (#1701). Such a finding
 * reports a mismatch between the change and what the PR description says, and sits on the line of
 * code the description disagrees with, but its author fixes it by editing the description. Its file
 * then stays unchanged, so the content check ({@link ModelStatusScreen}) held the model's {@code
 * resolved}, and the finding stayed open until a maintainer cleared or declined it (#1647).
 *
 * <p>A finding is read here only when its title has the PR, or its description, title or body,
 * stating or claiming something ({@link DescriptionGapScreen#namesPrText}), and it quotes at least
 * one passage that a cue naming the PR text attributes to it ({@link
 * DescriptionGapScreen#prTextQuotes}, the title and the description each read on its own); when it
 * suggests no code; and when it is rated below high. A code defect that quotes another document, a
 * thread reply, its own code, or the description only as its intent states the defect in its title,
 * and keeps the content check: so does one with suggested code, which is fixed in its file, and a
 * high or critical one, whatever the text says. With no PR text known, no finding is read.
 *
 * <p>Nothing here closes a finding: the model must still report it resolved. A title that says what
 * the PR text states, above a quote the text never held, reads as withdrawn, so a mistaken {@code
 * resolved} on it stands; that takes two mistakes of the model's.
 */
final class DescriptionClaims {

  private DescriptionClaims() {}

  /**
   * Reads of a PR text, its labels taken out and its markup read, for tests that pin one read per
   * listing or screen whatever the number of findings. Counted, never read, in production.
   */
  static final AtomicLong TEXT_READS = new AtomicLong();

  /** The labels {@link PromptSections#prContext} puts before the PR title and description. */
  private static final List<String> LABELS =
      List.of(PromptSections.TITLE_LABEL.strip(), PromptSections.DESCRIPTION_LABEL.strip());

  /**
   * Whether a finding quotes a passage of the PR text long enough to show it was taken out, and
   * whether the text still holds a passage it quotes, of any length.
   */
  private record Quoted(boolean judged, boolean held) {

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
    return withdrawn(finding, text(prText));
  }

  /** {@link #withdrawn(ReviewResponse.Finding, String)} against a text read at most once. */
  static boolean withdrawn(ReviewResponse.Finding finding, Text text) {
    var quoted = quoted(finding, text);
    return quoted.judged() && !quoted.held();
  }

  /**
   * {@link #withdrawn(ReviewResponse.Finding, String)} against {@code prText}, which it reads at
   * most once, however many findings it is asked about.
   */
  static Predicate<ReviewResponse.Finding> withdrawnIn(String prText) {
    var text = text(prText);
    return finding -> withdrawn(finding, text);
  }

  /**
   * Whether {@code prText} still holds a passage {@code finding} quotes from it. False for a
   * finding that is not read here.
   *
   * @param prText the PR title and description the review call was given, unfenced
   */
  static boolean stillHeld(ReviewResponse.Finding finding, String prText) {
    return stillHeld(finding, text(prText));
  }

  /** {@link #stillHeld(ReviewResponse.Finding, String)} against a text read at most once. */
  static boolean stillHeld(ReviewResponse.Finding finding, Text text) {
    return quoted(finding, text).held();
  }

  /**
   * {@code prText}, to be looked up for any number of findings: it is read, its labels taken out
   * and its markup read, the first time a finding is read here, and never again.
   *
   * @param prText the PR title and description the review call was given, unfenced; {@code null}
   *     when not known
   */
  static Text text(String prText) {
    return new Text(prText);
  }

  /** A PR text, read at most once ({@link #text}). */
  static final class Text {

    private final String prText;
    private Read read;

    private Text(String prText) {
      this.prText = prText;
    }

    private boolean known() {
      return prText != null && !prText.isBlank();
    }

    private Read read() {
      if (read == null) {
        read = Read.of(prText);
      }
      return read;
    }
  }

  /**
   * A PR text without its labels, as written and as GitHub shows its markup (#1701), each also
   * normalized: a passage held either way is held.
   */
  private record Read(String written, String source, String shown, String shownSource) {

    static Read of(String prText) {
      TEXT_READS.incrementAndGet();
      var written = withoutLabels(prText);
      var source = DescriptionGapScreen.normalize(written);
      var shown = MarkupText.shown(written);
      return new Read(
          written,
          source,
          shown,
          shown.equals(written) ? source : DescriptionGapScreen.normalize(shown));
    }

    /**
     * The PR's title and description out of {@code prText}, without the labels {@link
     * PromptSections#prContext} puts before them, which hold a ":" no PR text need hold.
     */
    private static String withoutLabels(String prText) {
      var titled = prText.startsWith(PromptSections.TITLE_LABEL);
      var text = titled ? prText.substring(PromptSections.TITLE_LABEL.length()) : prText;
      var description = titled ? text.indexOf('\n') + 1 : 0;
      return text.startsWith(PromptSections.DESCRIPTION_LABEL, description)
          ? text.substring(0, description)
              + text.substring(description + PromptSections.DESCRIPTION_LABEL.length())
          : text;
    }
  }

  private static Quoted quoted(ReviewResponse.Finding finding, Text text) {
    if (!text.known()
        || suggestsCode(finding)
        || !DescriptionGapScreen.namesPrText(finding.title())) {
      return Quoted.NONE;
    }
    var risk = RiskLevel.fromString(finding.risk());
    if (risk == RiskLevel.CRITICAL || risk == RiskLevel.HIGH) {
      return Quoted.NONE;
    }
    var read = text.read();
    var quotes =
        Stream.of(finding.title(), finding.description())
            .filter(Objects::nonNull)
            .flatMap(written -> DescriptionGapScreen.prTextQuotes(written).stream())
            .map(DescriptionClaims::withoutLabel)
            .toList();
    return new Quoted(
        quotes.stream().anyMatch(quote -> DescriptionGapScreen.judged(quote, read.source())),
        quotes.stream()
            .anyMatch(
                quote ->
                    DescriptionGapScreen.holds(quote, read.source(), read.written())
                        || DescriptionGapScreen.holds(quote, read.shownSource(), read.shown())));
  }

  /**
   * {@code quote} without the label it opens with, after any blanks and in any case: a title or
   * description quoted as the prompt shows it is looked up as the text is, without its label.
   */
  private static String withoutLabel(String quote) {
    var written = quote.strip();
    return LABELS.stream()
        .filter(label -> written.regionMatches(true, 0, label, 0, label.length()))
        .findFirst()
        .map(label -> written.substring(label.length()))
        .orElse(quote);
  }

  private static boolean suggestsCode(ReviewResponse.Finding finding) {
    return finding.suggestionNew() != null && !finding.suggestionNew().isBlank();
  }
}
