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
 * A pull request's text with its markup read as GitHub shows it, near enough to look a quoted
 * passage up in (#1701): {@code dated <b>2026-12-04</b>}, {@code dated&nbsp;2026-12-04}, {@code
 * dated <!-- x --> 2026-12-04} and {@code [dated](https://example.com) 2026-12-04} all show the
 * date. Each HTML comment and tag is taken out, leaving a blank; each inline link {@code
 * [text](destination)} or reference link {@code [text][label]} or {@code [text][]} shows its text,
 * a blank standing for the rest; and each character reference GitHub decodes is decoded.
 *
 * <p>It is no Markdown or HTML parser: a comparison such as {@code a<b and c>d} reads as a tag and
 * is taken out, and a tag or a link in a code span is read as one. A caller looks a passage up in
 * the text as written too, so this reading can only find more of the text, never less.
 *
 * <p>The text is read once, left to right, so the cost follows its length however much of it looks
 * like markup. A comment that never closes runs to the end, as GitHub hides it. A tag runs to its
 * {@code >}, and a link's text, destination or label to its closing bracket, over at most one line
 * ending, as CommonMark reads them; each stops at the next {@code <}, or {@code [}, where another
 * may start, so no stretch of the text is read more than a few times. A {@code &} that opens no
 * reference GitHub decodes within {@value #MAX_REFERENCE} characters stays as written.
 */
final class MarkupText {

  private MarkupText() {}

  /** Characters a character reference may hold between its {@code &} and its {@code ;}, at most. */
  static final int MAX_REFERENCE = 10;

  /**
   * Line endings a tag may hold between its {@code <} and its {@code >}, and a link's text,
   * destination or label inside its brackets, at most.
   */
  private static final int MAX_LINE_ENDINGS = 1;

  /** The named references decoded here; each stands for a character that separates words. */
  private static final Map<String, String> NAMED =
      Map.of("nbsp", " ", "amp", "&", "lt", "<", "gt", ">", "quot", "\"", "apos", "'");

  private static final String COMMENT_OPEN = "<!--";
  private static final String COMMENT_CLOSE = "-->";

  /** What a stretch of markup shows, and where the text goes on after it. */
  private record Piece(String shown, int end) {}

  /** {@code text} as GitHub shows its markup. */
  static String shown(String text) {
    var out = new StringBuilder(text.length());
    var at = 0;
    while (at < text.length()) {
      var piece = piece(text, at);
      if (piece == null) {
        out.append(text.charAt(at));
        at++;
      } else {
        out.append(piece.shown());
        at = piece.end();
      }
    }
    return out.toString();
  }

  /** The comment, tag, link or reference that starts at {@code at}; null when none does. */
  private static Piece piece(String text, int at) {
    return switch (text.charAt(at)) {
      case '<' -> markup(text, at);
      case '[' -> link(text, at);
      case '&' -> reference(text, at);
      default -> null;
    };
  }

  /**
   * The comment or tag that starts at {@code at}, shown as a blank; null when none does. A tag is a
   * {@code <}, an optional {@code /} and a letter, read to the first {@code >} before the next
   * {@code <} and over at most {@value #MAX_LINE_ENDINGS} line ending.
   */
  private static Piece markup(String text, int at) {
    if (text.startsWith(COMMENT_OPEN, at)) {
      var close = text.indexOf(COMMENT_CLOSE, at + COMMENT_OPEN.length());
      return new Piece(" ", close < 0 ? text.length() : close + COMMENT_CLOSE.length());
    }
    var i = at + 1;
    if (i < text.length() && text.charAt(i) == '/') {
      i++;
    }
    if (i >= text.length() || !isAsciiLetter(text.charAt(i))) {
      return null;
    }
    var lineEndings = 0;
    while (i < text.length() && text.charAt(i) != '<' && lineEndings <= MAX_LINE_ENDINGS) {
      if (text.charAt(i) == '>') {
        return new Piece(" ", i + 1);
      }
      if (text.charAt(i) == '\n') {
        lineEndings++;
      }
      i++;
    }
    return null;
  }

  /**
   * The inline or reference link that starts at {@code at}: its text, shown, then a blank standing
   * for its destination or label; null when none starts there. The text, the destination and the
   * label each close before any {@code [} and over at most {@value #MAX_LINE_ENDINGS} line ending.
   */
  private static Piece link(String text, int at) {
    var close = closing(text, at + 1, ']');
    if (close < 0 || close + 1 >= text.length()) {
      return null;
    }
    var after = text.charAt(close + 1);
    if (after != '(' && after != '[') {
      return null;
    }
    var end = closing(text, close + 2, after == '(' ? ')' : ']');
    return end < 0 ? null : new Piece(shown(text.substring(at + 1, close)) + " ", end + 1);
  }

  /**
   * Where the first {@code closer} from {@code from} stands, before any {@code [} and over at most
   * {@value #MAX_LINE_ENDINGS} line ending; -1 when none does.
   */
  private static int closing(String text, int from, char closer) {
    var lineEndings = 0;
    for (var i = from; i < text.length() && lineEndings <= MAX_LINE_ENDINGS; i++) {
      var c = text.charAt(i);
      if (c == closer) {
        return i;
      }
      if (c == '[') {
        return -1;
      }
      if (c == '\n') {
        lineEndings++;
      }
    }
    return -1;
  }

  /** The character reference that starts at {@code at}, decoded; {@code null} when none does. */
  private static Piece reference(String text, int at) {
    var limit = Math.min(text.length(), at + MAX_REFERENCE + 2);
    for (var i = at + 1; i < limit; i++) {
      var c = text.charAt(i);
      if (c == ';') {
        var decoded = decoded(text.substring(at + 1, i));
        return decoded == null ? null : new Piece(decoded, i + 1);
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
