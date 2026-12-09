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
import java.util.function.IntPredicate;

/**
 * A pull request's text with its markup read as GitHub shows it, near enough to look a quoted
 * passage up in (#1701): {@code dated <b>2026-12-04</b>}, {@code dated&nbsp;2026-12-04}, {@code
 * dated <!-- x --> 2026-12-04} and {@code [dated](https://example.com) 2026-12-04} all show the
 * date. Each HTML comment and tag is taken out, leaving a blank; each inline link {@code
 * [text](destination)} or reference link {@code [text][label]} or {@code [text][]} shows its text,
 * a blank standing for the rest; and each character reference GitHub decodes is decoded.
 *
 * <p>It is no Markdown or HTML parser: a tag or a link in a code span is read as one, and a few
 * rarer forms are read otherwise than GitHub reads them (the limits AGENTS.md lists under #1701). A
 * caller looks a passage up in the text as written too, so this reading can only find more of the
 * text, never less.
 *
 * <p>The text is read once, left to right, so the cost follows its length however much of it looks
 * like markup. A comment that never closes runs to the end, as GitHub hides it. A tag is read by
 * CommonMark's grammar for one, a blank or a quoted value in it over at most one line ending, and
 * the first character that grammar refuses ends it; a link's text, destination or label runs to its
 * closing bracket over at most one line ending. Each stops at the next {@code <}, or {@code [},
 * where another may start, so no stretch of the text is read more than a few times. A {@code &}
 * that opens no reference GitHub decodes within {@value #MAX_REFERENCE} characters stays as
 * written.
 */
final class MarkupText {

  private MarkupText() {}

  /** Characters a character reference may hold between its {@code &} and its {@code ;}, at most. */
  static final int MAX_REFERENCE = 10;

  /**
   * Line endings a blank or a quoted value inside a tag, and a link's text, destination or label
   * inside its brackets, may hold at most.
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
   * The comment or tag that starts at {@code at}, shown as a blank; null when none does. A tag is
   * read as CommonMark's grammar has it: {@code <}, or {@code </} for a closing tag, and a name of
   * letters, digits and hyphens starting with a letter; for an opening tag, attributes, each after
   * a blank, named {@code [A-Za-z_:][A-Za-z0-9_.:-]*}, with or without an {@code =} and a value;
   * then a blank, for an opening tag an optional {@code /}, and {@code >}. A blank is spaces and
   * tabs with at most {@value #MAX_LINE_ENDINGS} line ending, and a quoted value holds no more. The
   * first character the grammar refuses ends the attempt, and so does a {@code <}, even in a quoted
   * value.
   */
  private static Piece markup(String text, int at) {
    if (text.startsWith(COMMENT_OPEN, at)) {
      var close = text.indexOf(COMMENT_CLOSE, at + COMMENT_OPEN.length());
      return new Piece(" ", close < 0 ? text.length() : close + COMMENT_CLOSE.length());
    }
    var closingTag = at + 1 < text.length() && text.charAt(at + 1) == '/';
    var i = closingTag ? at + 2 : at + 1;
    if (i >= text.length() || !isAsciiLetter(text.charAt(i))) {
      return null;
    }
    i = skip(text, i + 1, c -> isAsciiLetter(c) || isAsciiDigit(c) || c == '-');
    if (!closingTag) {
      for (var next = attribute(text, i); next > i; next = attribute(text, i)) {
        i = next;
      }
    }
    i = blank(text, i);
    if (!closingTag && i < text.length() && text.charAt(i) == '/') {
      i++;
    }
    return i < text.length() && text.charAt(i) == '>' ? new Piece(" ", i + 1) : null;
  }

  /**
   * Where the attribute a blank at {@code from} leads to ends: its name, then, blanks around it
   * allowed, an optional {@code =} and value. {@code from} when no attribute starts there, or when
   * its {@code =} has no value, which no tag can hold.
   */
  private static int attribute(String text, int from) {
    var name = blank(text, from);
    if (name == from || name >= text.length() || !isAttributeStart(text.charAt(name))) {
      return from;
    }
    var end =
        skip(text, name + 1, c -> isAttributeStart(c) || isAsciiDigit(c) || c == '.' || c == '-');
    var equals = blank(text, end);
    if (equals >= text.length() || text.charAt(equals) != '=') {
      return end;
    }
    var value = value(text, blank(text, equals + 1));
    return value < 0 ? from : value;
  }

  /**
   * Where the attribute value at {@code from} ends; -1 when none starts there. A quoted value runs
   * to its closing quote, before any {@code <} and over at most {@value #MAX_LINE_ENDINGS} line
   * ending; an unquoted one holds no blank, quote, {@code =}, {@code <}, {@code >} or backtick.
   */
  private static int value(String text, int from) {
    if (from >= text.length()) {
      return -1;
    }
    var quote = text.charAt(from);
    if (quote == '"' || quote == '\'') {
      return quotedValue(text, from, quote);
    }
    var end = skip(text, from, c -> c > ' ' && "\"'=<>`".indexOf(c) < 0);
    return end > from ? end : -1;
  }

  /**
   * Where the value the {@code quote} at {@code from} opens ends, past its closing quote; -1 when a
   * {@code <} or a line ending past the first {@value #MAX_LINE_ENDINGS} comes first.
   */
  private static int quotedValue(String text, int from, char quote) {
    var lineEndings = 0;
    for (var i = from + 1; i < text.length() && text.charAt(i) != '<'; i++) {
      var c = text.charAt(i);
      if (c == quote) {
        return i + 1;
      }
      if (c == '\n' && ++lineEndings > MAX_LINE_ENDINGS) {
        return -1;
      }
    }
    return -1;
  }

  /**
   * Where the blank at {@code from} ends: past its spaces and tabs, or at a line ending past the
   * first {@value #MAX_LINE_ENDINGS}, which no tag holds.
   */
  private static int blank(String text, int from) {
    var lineEndings = 0;
    var i = from;
    while (i < text.length() && isBlank(text.charAt(i))) {
      if (text.charAt(i) == '\n' && ++lineEndings > MAX_LINE_ENDINGS) {
        return i;
      }
      i++;
    }
    return i;
  }

  /** Where the run of characters from {@code from} that {@code part} accepts ends. */
  private static int skip(String text, int from, IntPredicate part) {
    var i = from;
    while (i < text.length() && part.test(text.charAt(i))) {
      i++;
    }
    return i;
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

  private static boolean isAsciiLetter(int c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
  }

  private static boolean isAsciiDigit(int c) {
    return c >= '0' && c <= '9';
  }

  private static boolean isAttributeStart(int c) {
    return isAsciiLetter(c) || c == '_' || c == ':';
  }

  /** A space, a tab, or a line ending, {@code \r\n} or {@code \n}. */
  private static boolean isBlank(char c) {
    return c == ' ' || c == '\t' || c == '\n' || c == '\r';
  }
}
