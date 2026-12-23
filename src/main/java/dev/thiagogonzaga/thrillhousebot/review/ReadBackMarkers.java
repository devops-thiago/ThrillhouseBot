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

/**
 * The hidden lines by which a later round recognizes what an earlier one posted, whatever language
 * its visible text is in (#1260). Comments posted before the markers existed carry only the English
 * text, so every reader accepts that too.
 *
 * <p>Model text cannot spell a marker outside code: every {@code <} it carries is escaped. Inside
 * code it is posted as written, so a reader takes a marker only where the bot writes it: a line of
 * its own outside every fenced block ({@link PostedFences}), the end of a bullet, or the lines a
 * summary opens with ({@link #header}).
 */
final class ReadBackMarkers {

  /** The line above a part of a review body that is the bot's own verdict prose. */
  static final String STATUS = "<!-- thrillhousebot:status-body v=1 -->";

  /** Opens a block naming previous findings: the delta section and the closed and open lists. */
  static final String PREVIOUS_START = "<!-- thrillhousebot:section=previous v=1 -->";

  /** Closes the block {@link #PREVIOUS_START} opens. */
  static final String PREVIOUS_END = "<!-- thrillhousebot:section-end=previous v=1 -->";

  /** The line above the summary's Description vs. Implementation heading. */
  static final String GAPS = "<!-- thrillhousebot:section=gaps v=1 -->";

  /**
   * Before and after the finding a gap bullet of its own names. The closing one ends the bullet,
   * which is where a reader looks: a bullet quoting the marker in code ends with the code span.
   */
  static final String GAP_FINDING = "<!-- thrillhousebot:gap=finding v=1 -->";

  /** At the end of a linked-issue criterion line that points at a finding. */
  static final String GAP_CRITERION_FINDING = "<!-- thrillhousebot:gap=criterion-finding v=1 -->";

  /**
   * Ends a bullet that is the line of a criterion's record ({@link LinkedIssueRecords}): the line
   * is rebuilt every round from the verdicts given on the head under review, so the next round does
   * not carry it as a gap. A bullet of model text cannot end in it: a {@code <!--} outside a code
   * span is escaped when the bullet is rendered, and a code span ends in a backtick.
   */
  static final String GAP_CRITERION_RECORD = "<!-- thrillhousebot:gap=criterion-record v=1 -->";

  /**
   * The line above the summary's footer rule. The footer's own text depends on the branding
   * settings, so a sentence placed above the footer is placed by this marker.
   */
  static final String FOOTER = "<!-- thrillhousebot:footer v=1 -->";

  /** Opens the comment that carries a review GitHub refused as a review. */
  static final String REFUSED_REVIEW = "<!-- thrillhousebot:refused-review v=1 -->";

  /** How every hidden line of the bot's opens. */
  private static final String OPENING = "<!-- thrillhousebot:";

  private ReadBackMarkers() {}

  /**
   * The hidden lines a summary comment opens with, stripped: its marker, then the lines written
   * under it before any visible text (the description's fingerprint, the head, the findings). Each
   * is read here and nowhere else in the comment, since a line further down can be text the comment
   * quotes. A comment that opens with anything else has none.
   */
  static List<String> header(String body) {
    return body.lines().map(String::strip).takeWhile(line -> line.startsWith(OPENING)).toList();
  }

  /**
   * {@code text} marked as the bot's own verdict prose, or {@code text} itself when it is blank or
   * already opens with the marker.
   */
  static String markedAsStatus(String text) {
    return text.isBlank() || text.startsWith(STATUS) ? text : STATUS + "\n" + text;
  }

  /**
   * Whether {@code body}, of a comment by the bot, is a review GitHub refused as a review: one that
   * opens with {@link #REFUSED_REVIEW}. Only the first line is read, where no code block can have
   * begun, so text a model wrote never counts. A comment posted before the marker existed does not
   * count either, nor does one the write path put a notice of a lost reply ahead of.
   */
  static boolean isRefusedReview(String body) {
    return body.startsWith(REFUSED_REVIEW + "\n") || body.startsWith(REFUSED_REVIEW + "\r\n");
  }

  /** Whether a rendered gap bullet names a finding, so is not a gap of its own. */
  static boolean namesFinding(String bullet) {
    return bullet.endsWith(GAP_FINDING) || bullet.endsWith(GAP_CRITERION_FINDING);
  }
}
