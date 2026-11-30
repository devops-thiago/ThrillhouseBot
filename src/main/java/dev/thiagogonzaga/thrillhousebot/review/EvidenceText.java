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

/**
 * One line of model text written into a {@code Linked issue} line, made to stand on its own there:
 * its code spans are its own ({@link #selfContained}), and when it is too long it is cut where a
 * reader can still read it ({@link #cut}). A code span is read as CommonMark and {@link
 * MarkdownProse} read it: a run of backticks opens one that the next run of the same length closes,
 * and outside a span a backslash takes the next character as it is.
 */
final class EvidenceText {

  private EvidenceText() {}

  /** What a cut between two words leaves hanging at the end of what it keeps. */
  private static final String DANGLING = " ,;:.([{—–-\\";

  /** Characters of an entity after its ampersand, at most: "#x1F600;" and "thinsp;" fit. */
  private static final int MAX_ENTITY_CHARS = 10;

  /** What joins two signs into one character: the zero-width joiner. */
  private static final int JOINER = 0x200D;

  /** The first and the last of the skin tones that follow a sign and belong to it. */
  private static final int FIRST_TONE = 0x1F3FB;

  private static final int LAST_TONE = 0x1F3FF;

  /**
   * A code span of a text.
   *
   * @param start where its opening run starts
   * @param content where its content starts
   * @param contentEnd where its closing run starts
   * @param end where its closing run ends
   */
  private record Span(int start, int content, int contentEnd, int end) {}

  /**
   * {@code text} with a backslash before each backtick that no run of the same length closes. Such
   * a backtick would otherwise pair with one in the text written before or after this one on the
   * line, and show what stands between them as code. Closed spans and escaped characters are left
   * as they are.
   */
  static String selfContained(String text) {
    var out = new StringBuilder(text.length() + 8);
    var from = 0;
    for (var span : spans(text)) {
      out.append(escapedRuns(text.substring(from, span.start())));
      out.append(text, span.start(), span.end());
      from = span.end();
    }
    return out.append(escapedRuns(text.substring(from))).toString();
  }

  /** {@code text}, which holds no span, with each of its unescaped backticks escaped. */
  private static String escapedRuns(String text) {
    var out = new StringBuilder(text.length() + 8);
    var i = 0;
    while (i < text.length()) {
      var c = text.charAt(i);
      if (c == '\\' && i + 1 < text.length()) {
        out.append(c).append(text.charAt(i + 1));
        i += 2;
      } else {
        out.append(c == '`' ? "\\`" : c);
        i++;
      }
    }
    return out.toString();
  }

  /** The code spans of {@code text}, in order. */
  private static List<Span> spans(String text) {
    var spans = new ArrayList<Span>();
    var i = 0;
    while (i < text.length()) {
      var c = text.charAt(i);
      if (c == '\\') {
        i += 2;
      } else if (c == '`') {
        var content = runEnd(text, i);
        var close = closingRun(text, content, content - i);
        if (close >= 0) {
          spans.add(new Span(i, content, close, close + content - i));
        }
        i = close < 0 ? content : close + content - i;
      } else {
        i++;
      }
    }
    return spans;
  }

  /** Where the run of backticks holding position {@code at} ends. */
  private static int runEnd(String text, int at) {
    var end = at;
    while (end < text.length() && text.charAt(end) == '`') {
      end++;
    }
    return end;
  }

  /** Where the next run of exactly {@code length} backticks starts from {@code from} on, or -1. */
  private static int closingRun(String text, int from, int length) {
    var close = text.indexOf('`', from);
    while (close >= 0) {
      var closeEnd = runEnd(text, close);
      if (closeEnd - close == length) {
        return close;
      }
      close = text.indexOf('`', closeEnd);
    }
    return -1;
  }

  /**
   * {@code text} held to {@code limit} characters, an ellipsis ending one that was longer. It ends
   * between two words, at the last blank that fits, with the punctuation left hanging there dropped
   * ("issued; (" reads "issued…"), when that keeps six tenths of the limit. Otherwise a long word
   * fills the room and the cut falls inside it: "See " before a 300-character path keeps the path's
   * start rather than "See…".
   *
   * <p>A cut never falls inside a character written as several {@code char}s (a surrogate pair, a
   * letter with its combining marks, signs joined into one), inside an entity ("&amp;amp;"),
   * between a backslash and the character it escapes, or inside a run of backticks. One inside a
   * code span closes the span with the run that opened it, after a blank when the code kept ends in
   * a backtick, so the code is still shown as code and the span cannot run on; one inside a span's
   * opening run keeps nothing of the span. When that leaves nothing at all, the backticks go, with
   * the backslash before an escaped one, and the text is cut as text ({@link #opening}). A limit
   * with no room for a character and the ellipsis gives the ellipsis alone, or nothing.
   */
  static String cut(String text, int limit) {
    if (text.length() <= limit) {
      return text;
    }
    if (limit < 2) {
      // No room for a character and the ellipsis.
      return limit < 1 ? "" : "…";
    }
    var spans = spans(text);
    var room = limit - 1;
    var blank = text.lastIndexOf(' ', room);
    var atWord = blank <= 0 ? "" : withoutDangling(within(text, spans, blank, room));
    var kept = atWord.length() >= limit * 6 / 10 ? atWord : within(text, spans, room, room);
    if (!kept.isEmpty()) {
      return kept.stripTrailing() + "…";
    }
    // Nothing whole fits: the text opens with a run of backticks, or with one character, longer
    // than the room. It is kept as text, without its backticks.
    var plain = text.replace("\\`", "").replace("`", "");
    return plain.length() <= limit ? plain : opening(plain, room) + "…";
  }

  /**
   * The first {@code room} characters of {@code text}, which holds no backtick and is longer: up to
   * the last position that splits nothing, or, when one character fills the room (a letter under
   * hundreds of combining marks), up to the last code point that fits. Part of such a character is
   * shown then; there is no whole one to show.
   */
  private static String opening(String text, int room) {
    var at = whole(text, room);
    if (at == 0) {
      at = Character.isLowSurrogate(text.charAt(room)) ? room - 1 : room;
    }
    return text.substring(0, at);
  }

  /** The longest part of {@code text} ending at {@code from} or before it that fits the room. */
  private static String within(String text, List<Span> spans, int from, int room) {
    var at = from;
    var kept = upTo(text, spans, whole(text, at));
    while (kept.length() > room) {
      // A span closed after the cut is longer than the cut: step back by what does not fit.
      at -= kept.length() - room;
      kept = upTo(text, spans, whole(text, Math.max(at, 0)));
    }
    return kept;
  }

  /** {@code text} up to {@code at}, with the span that position falls in closed or left out. */
  private static String upTo(String text, List<Span> spans, int at) {
    for (var span : spans) {
      if (span.start() < at && at < span.end()) {
        var code = text.substring(span.content(), Math.min(at, span.contentEnd())).stripTrailing();
        var run = text.substring(span.start(), span.content());
        return code.isEmpty()
            ? text.substring(0, span.start())
            : text.substring(0, span.content()) + code + (code.endsWith("`") ? " " : "") + run;
      }
    }
    return text.substring(0, at);
  }

  /** The last position at {@code at} or before it that splits nothing a reader sees as one. */
  private static int whole(String text, int at) {
    var position = at;
    var settled = false;
    while (!settled && position > 0) {
      var back = stepBack(text, position);
      settled = back == position;
      position = back;
    }
    return position;
  }

  /** {@code at}, or the position before it when a cut at {@code at} would split something. */
  private static int stepBack(String text, int at) {
    var before = text.codePointBefore(at);
    if (Character.isLowSurrogate(text.charAt(at))
        || (text.charAt(at) == '`' && text.charAt(at - 1) == '`')
        || escapes(text, at)) {
      return at - 1;
    }
    if (belongsToThePrevious(text.codePointAt(at)) || before == JOINER) {
      return at - Character.charCount(before);
    }
    var entity = entityStart(text, at);
    return entity < 0 ? at : entity;
  }

  /** Whether the character before {@code at} is a backslash escaping the one at {@code at}. */
  private static boolean escapes(String text, int at) {
    var slashes = 0;
    while (slashes < at && text.charAt(at - 1 - slashes) == '\\') {
      slashes++;
    }
    return slashes % 2 != 0;
  }

  /** Whether {@code codePoint} is drawn as part of the character before it. */
  private static boolean belongsToThePrevious(int codePoint) {
    var type = Character.getType(codePoint);
    return type == Character.NON_SPACING_MARK
        || type == Character.ENCLOSING_MARK
        || type == Character.COMBINING_SPACING_MARK
        || codePoint == JOINER
        || (codePoint >= FIRST_TONE && codePoint <= LAST_TONE);
  }

  /**
   * Where the entity that position {@code at} falls inside starts, or -1: an ampersand at most
   * {@value #MAX_ENTITY_CHARS} letters, digits or {@code #} before it, with a semicolon closing the
   * same run at {@code at} or after it.
   */
  private static int entityStart(String text, int at) {
    var start = at - 1;
    while (start > 0 && at - start <= MAX_ENTITY_CHARS && entityCharacter(text.charAt(start))) {
      start--;
    }
    if (start < 0 || text.charAt(start) != '&') {
      return -1;
    }
    var end = at;
    while (end < text.length()
        && end - start <= MAX_ENTITY_CHARS
        && entityCharacter(text.charAt(end))) {
      end++;
    }
    return end < text.length() && text.charAt(end) == ';' ? start : -1;
  }

  private static boolean entityCharacter(char c) {
    return c == '#' || (c < 128 && Character.isLetterOrDigit(c));
  }

  /**
   * {@code text} without the blanks and the opening or joining punctuation it ends with. A
   * semicolon that closes an entity stays, and so does what a code span ends with.
   */
  private static String withoutDangling(String text) {
    var end = text.length();
    while (end > 0
        && DANGLING.indexOf(text.charAt(end - 1)) >= 0
        && !(text.charAt(end - 1) == ';' && entityStart(text, end - 1) >= 0)) {
      end--;
    }
    return text.substring(0, end);
  }
}
