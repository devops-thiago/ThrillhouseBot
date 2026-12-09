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

import java.util.Map;

/**
 * A pull request's text with its HTML read as GitHub shows it, near enough to look a quoted passage
 * up in (#1701): {@code dated <b>2026-12-04</b>}, {@code dated&nbsp;2026-12-04} and {@code dated
 * <!-- x --> 2026-12-04} all show the date. Each comment and tag is taken out, leaving a blank, and
 * each character reference GitHub decodes is decoded.
 *
 * <p>It is no HTML parser: a comparison such as {@code a<b and c>d} reads as a tag and is taken
 * out, as is a tag in a code span. A caller looks a passage up in the text as written too, so this
 * reading can only find more of the text, never less.
 *
 * <p>The text is read once, left to right, so the cost follows its length however much of it looks
 * like markup: a comment that never closes runs to the end, as GitHub hides it; a {@code <} that
 * opens no tag before the next {@code <} or line break stays, as does a {@code &} that opens no
 * reference GitHub decodes within {@value #MAX_REFERENCE} characters.
 */
final class MarkupText {

  private MarkupText() {}

  /** Characters a character reference may hold between its {@code &} and its {@code ;}, at most. */
  static final int MAX_REFERENCE = 10;

  /** The named references decoded here; each stands for a character that separates words. */
  private static final Map<String, String> NAMED =
      Map.of("nbsp", " ", "amp", "&", "lt", "<", "gt", ">", "quot", "\"", "apos", "'");

  private static final String COMMENT_OPEN = "<!--";
  private static final String COMMENT_CLOSE = "-->";

  /** A character reference and where the text goes on after it. */
  private record Reference(String decoded, int end) {}

  /** {@code text} as GitHub shows its markup. */
  static String shown(String text) {
    var out = new StringBuilder(text.length());
    var at = 0;
    while (at < text.length()) {
      var markup = markupEnd(text, at);
      var reference = markup < 0 ? reference(text, at) : null;
      if (markup >= 0) {
        out.append(' ');
        at = markup;
      } else if (reference != null) {
        out.append(reference.decoded());
        at = reference.end();
      } else {
        out.append(text.charAt(at));
        at++;
      }
    }
    return out.toString();
  }

  /**
   * Where the comment or tag that starts at {@code at} ends; -1 when none starts there. A tag is a
   * {@code <}, an optional {@code /} and a letter, read to the first {@code >} before the next
   * {@code <} or line break.
   */
  private static int markupEnd(String text, int at) {
    if (text.charAt(at) != '<') {
      return -1;
    }
    if (text.startsWith(COMMENT_OPEN, at)) {
      var close = text.indexOf(COMMENT_CLOSE, at + COMMENT_OPEN.length());
      return close < 0 ? text.length() : close + COMMENT_CLOSE.length();
    }
    var i = at + 1;
    if (i < text.length() && text.charAt(i) == '/') {
      i++;
    }
    if (i >= text.length() || !isAsciiLetter(text.charAt(i))) {
      return -1;
    }
    while (i < text.length() && text.charAt(i) != '<' && text.charAt(i) != '\n') {
      if (text.charAt(i) == '>') {
        return i + 1;
      }
      i++;
    }
    return -1;
  }

  /** The character reference that starts at {@code at}, decoded; {@code null} when none does. */
  private static Reference reference(String text, int at) {
    if (text.charAt(at) != '&') {
      return null;
    }
    var limit = Math.min(text.length(), at + MAX_REFERENCE + 2);
    for (var i = at + 1; i < limit; i++) {
      var c = text.charAt(i);
      if (c == ';') {
        var decoded = decoded(text.substring(at + 1, i));
        return decoded == null ? null : new Reference(decoded, i + 1);
      }
      if (!isAsciiLetter(c) && !Character.isDigit(c) && c != '#') {
        return null;
      }
    }
    return null;
  }

  /** What the reference named {@code name} (between {@code &} and {@code ;}) stands for. */
  private static String decoded(String name) {
    if (!name.startsWith("#")) {
      return NAMED.get(name);
    }
    var hex = name.length() > 1 && (name.charAt(1) == 'x' || name.charAt(1) == 'X');
    var digits = name.substring(hex ? 2 : 1);
    var radix = hex ? 16 : 10;
    // Six hex or seven decimal digits reach past the last code point, and no further.
    if (digits.isEmpty()
        || digits.length() > (hex ? 6 : 7)
        || digits.chars().anyMatch(c -> Character.digit(c, radix) < 0)) {
      return null;
    }
    var code = Integer.parseInt(digits, radix);
    return Character.isValidCodePoint(code) ? Character.toString(code) : null;
  }

  private static boolean isAsciiLetter(char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
  }
}
