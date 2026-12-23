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
package dev.thiagogonzaga.thrillhousebot.review.ai;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The code spans of one line of model text, read as CommonMark and {@code MarkdownProse} read them:
 * a run of backticks opens one that the next run of the same length closes, and outside a span a
 * backslash takes the next character as it is. A text cut into sentences or clauses is cut outside
 * its spans ({@link #inside}), so a cut takes a span whole and never leaves a backtick whose
 * partner it took to pair with a later span (#1667).
 */
public final class CodeSpans {

  /** A line break as the summary's sentence rules read one: {@code \\R}. */
  private static final Pattern LINE_BREAK = Pattern.compile("\\R");

  private CodeSpans() {}

  /**
   * A code span of a text.
   *
   * @param start where its opening run starts
   * @param content where its content starts
   * @param contentEnd where its closing run starts
   * @param end where its closing run ends
   */
  public record Span(int start, int content, int contentEnd, int end) {}

  /**
   * {@code text} with a backslash before each backtick that no run of the same length closes. Such
   * a backtick would otherwise pair with one in the text written before or after this one on the
   * line, and show what stands between them as code. Closed spans and escaped characters are left
   * as they are.
   */
  public static String selfContained(String text) {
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
   * The spans are searched by halves, so a caller asking about every sentence end of a long text
   * pays for no more than the spans it holds.
   *
   * @param spans the code spans of the text {@code at} indexes ({@link #spans}), resolved once by a
   *     caller that asks about many positions of the same text
   */
  public static int endAt(int at, List<Span> spans) {
    var low = 0;
    var high = spans.size() - 1;
    // The last span that starts before the position is the only one that can hold it.
    var before = -1;
    while (low <= high) {
      var middle = (low + high) >>> 1;
      if (spans.get(middle).start() < at) {
        before = middle;
        low = middle + 1;
      } else {
        high = middle - 1;
      }
    }
    return before >= 0 && at < spans.get(before).end() ? spans.get(before).end() : at;
  }

  /** Whether {@code at} falls inside one of {@code spans}, past its opening backtick. */
  public static boolean inside(int at, List<Span> spans) {
    return endAt(at, spans) != at;
  }

  /**
   * The code spans of {@code text} as a renderer that keeps only spans opening and closing on one
   * line reads them ({@code MarkdownProse.block}): each line's spans, read on that line alone, in
   * order. A line ends at the same break the summary's sentences use, {@code \\R}, so a line
   * separator such as U+2028 splits a span the same way a line feed does.
   */
  public static List<Span> spansByLine(String text) {
    var spans = new ArrayList<Span>();
    var breaks = LINE_BREAK.matcher(text);
    var start = 0;
    while (breaks.find()) {
      addLine(spans, text, start, breaks.start());
      start = breaks.end();
    }
    addLine(spans, text, start, text.length());
    return spans;
  }

  private static void addLine(List<Span> spans, String text, int start, int end) {
    for (var span : spans(text.substring(start, end))) {
      spans.add(
          new Span(
              start + span.start(),
              start + span.content(),
              start + span.contentEnd(),
              start + span.end()));
    }
  }

  /**
   * The code spans of {@code text}, in order, read in one pass: the runs of backticks are found
   * once, and each run that may open a span looks its closing run up among the later runs of its
   * length.
   */
  public static List<Span> spans(String text) {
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
  public static boolean escaped(String text, int at) {
    var slashes = 0;
    while (slashes < at && text.charAt(at - 1 - slashes) == '\\') {
      slashes++;
    }
    return slashes % 2 != 0;
  }
}
