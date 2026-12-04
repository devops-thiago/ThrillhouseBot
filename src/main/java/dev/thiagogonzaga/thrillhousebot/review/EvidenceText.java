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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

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
  private static final String DANGLING = " ,:.([{—–-";

  /**
   * An HTML entity as CommonMark reads one: a name, or a decimal or hexadecimal number, between
   * {@code &} and {@code ;}. The renderer passes {@code &} through, so a cut inside one would show
   * what is left of it as written.
   */
  private static final Pattern ENTITY =
      Pattern.compile("&(?:[A-Za-z][A-Za-z0-9]{1,31}+|#\\d{1,7}+|#[xX][0-9A-Fa-f]{1,6}+);");

  /** The length of the longest text {@link #ENTITY} matches. */
  private static final int LONGEST_ENTITY = 34;

  /**
   * A code span of a text.
   *
   * @param start where its opening run starts
   * @param content where its content starts
   * @param contentEnd where its closing run starts
   * @param end where its closing run ends
   */
  record Span(int start, int content, int contentEnd, int end) {}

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

  /**
   * {@code at}, or where the code span it falls inside ends, so a text cut at the position this
   * returns keeps that span whole. A position outside every span, or at the end of one, is itself.
   *
   * @param spans the code spans of the text {@code at} indexes, resolved once by a caller that asks
   *     about many positions of the same text
   */
  static int spanEndAt(int at, List<Span> spans) {
    for (var span : spans) {
      if (span.start() < at && at < span.end()) {
        return span.end();
      }
    }
    return at;
  }

  /**
   * The code spans of {@code text}, in order, read in one pass: the runs of backticks are found
   * once, and each run that may open a span looks its closing run up among the later runs of its
   * length.
   */
  static List<Span> spans(String text) {
    var starts = new ArrayList<Integer>();
    var byLength = new HashMap<Integer, List<Integer>>();
    var i = 0;
    while (i < text.length()) {
      if (text.charAt(i) != '`') {
        i++;
        continue;
      }
      var end = i;
      while (end < text.length() && text.charAt(end) == '`') {
        end++;
      }
      byLength.computeIfAbsent(end - i, length -> new ArrayList<>()).add(starts.size() / 2);
      starts.add(i);
      starts.add(end);
      i = end;
    }
    var spans = new ArrayList<Span>();
    var next = new HashMap<Integer, Integer>();
    var run = 0;
    while (run < starts.size() / 2) {
      var start = starts.get(2 * run);
      var end = starts.get(2 * run + 1);
      // Outside a span a backslash takes the backtick after it: the run opens one later.
      var open = start + (escaped(text, start) ? 1 : 0);
      var closing = closingRun(byLength.get(end - open), next, end - open, run);
      if (open < end && closing >= 0) {
        spans.add(new Span(open, end, starts.get(2 * closing), starts.get(2 * closing + 1)));
        run = closing;
      }
      run++;
    }
    return spans;
  }

  /**
   * The first run after run {@code after} among {@code runs}, the runs of one length in order, or
   * -1. {@code next} remembers how far each length's list was read, so every list is walked once.
   */
  private static int closingRun(
      List<Integer> runs, Map<Integer, Integer> next, int length, int after) {
    if (runs == null) {
      return -1;
    }
    var at = next.getOrDefault(length, 0);
    while (at < runs.size() && runs.get(at) <= after) {
      at++;
    }
    next.put(length, at);
    return at < runs.size() ? runs.get(at) : -1;
  }

  /** Whether the character at {@code at} follows a backslash that escapes it. */
  private static boolean escaped(String text, int at) {
    var slashes = 0;
    while (slashes < at && text.charAt(at - 1 - slashes) == '\\') {
      slashes++;
    }
    return slashes % 2 != 0;
  }

  /**
   * {@code text} held to {@code limit} characters, an ellipsis ending one that was longer. It ends
   * between two words, at the last blank that fits, with the punctuation left hanging there dropped
   * ("issued, (" reads "issued…"), when that keeps six tenths of the limit. Otherwise a long word
   * fills the room and the cut falls inside it: "See " before a 300-character path keeps the path's
   * start rather than "See…".
   *
   * <p>A cut never falls between the two {@code char}s of one character, inside a run of backticks,
   * inside an HTML entity, or between a backslash and the character it escapes. One inside a code
   * span closes the span with the run that opened it, after a blank when the code kept ends in a
   * backtick, so the code is still shown as code and the span cannot run on; one inside a span's
   * opening run keeps nothing of the span. When that leaves nothing at all (the text opens with a
   * run of backticks longer than the room), the backticks go, with the backslash before an escaped
   * one, and the text is cut as text. A limit of one character gives the ellipsis alone, or nothing
   * for a text of backticks only, and one with no room nothing.
   */
  static String cut(String text, int limit) {
    if (text.length() <= limit) {
      return text;
    }
    if (limit < 1) {
      return "";
    }
    var spans = spans(text);
    var room = limit - 1;
    var blank = text.lastIndexOf(' ', room);
    var atWord = blank <= 0 ? "" : withoutDangling(within(text, spans, blank, room));
    var kept = atWord.length() >= limit * 6 / 10 ? atWord : within(text, spans, room, room);
    if (!kept.isEmpty()) {
      return kept.stripTrailing() + "…";
    }
    var plain = text.replace("\\`", "").replace("`", "");
    return plain.length() <= limit ? plain : plain.substring(0, whole(plain, room)) + "…";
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
        if (code.isEmpty()) {
          return text.substring(0, span.start());
        }
        var beforeRun = code.endsWith("`") ? " " : "";
        return text.substring(0, span.content()) + code + beforeRun + run;
      }
    }
    return text.substring(0, at);
  }

  /**
   * The last position at {@code at}, which is inside {@code text}, or before it that splits neither
   * a character written as two {@code char}s, nor a run of backticks, nor an HTML entity, nor a
   * backslash from the character it escapes.
   */
  private static int whole(String text, int at) {
    var position = at;
    while (position > 0
        && (Character.isLowSurrogate(text.charAt(position))
            || (text.charAt(position) == '`' && text.charAt(position - 1) == '`')
            || escaped(text, position))) {
      position--;
    }
    return outsideEntity(text, position);
  }

  /**
   * {@code at}, or where the entity it falls inside starts. An entity has no blank, backtick,
   * backslash or character written as two {@code char}s, so the position {@link #whole} steps back
   * to is still whole. A {@code &} after a backslash that escapes it starts no entity.
   */
  private static int outsideEntity(String text, int at) {
    var from = Math.max(0, at - LONGEST_ENTITY + 1);
    var amp = at - 1;
    while (amp >= from && text.charAt(amp) != '&') {
      amp--;
    }
    if (amp < from || escaped(text, amp)) {
      return at;
    }
    var entity = ENTITY.matcher(text).region(amp, text.length());
    return entity.lookingAt() && entity.end() > at ? amp : at;
  }

  /** {@code text} without the blanks and the opening or joining punctuation it ends with. */
  private static String withoutDangling(String text) {
    var end = text.length();
    while (end > 0 && DANGLING.indexOf(text.charAt(end - 1)) >= 0) {
      end--;
    }
    return text.substring(0, end);
  }
}
