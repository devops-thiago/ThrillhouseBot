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
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rewrites model-written markdown so that what GitHub renders from it cannot notify anyone, cannot
 * carry raw HTML, and cannot offer a committable suggestion, while its ordinary markdown and its
 * code still read the same. {@link MarkdownSafe} is the entry point.
 *
 * <p>Whether a character sits in code or in prose decides how it is treated, and a screen that
 * guesses that differently from GitHub leaves a way through: text it took for code is posted
 * untouched and rendered as prose. So the text is not only screened but rewritten into a form with
 * one reading:
 *
 * <ul>
 *   <li>a fenced block, wherever it was nested, is emitted as a top-level backtick fence longer
 *       than any backtick run inside it, with each content line as it was written. Whatever stood
 *       around it (a list marker on its line, quote markers, any indentation), its opening and
 *       closing lines start at the first column, an empty line stands before the opening one and
 *       after the closing one, and a list marker that held nothing but the block is not posted: a
 *       marker alone on the line under a paragraph makes that paragraph a heading. Whether a block
 *       left inside a list item is still a block depends on how GitHub reads the lines around it,
 *       which is not predicted here;
 *   <li>a code span that opens and closes on one line is kept as it was written, unless it holds a
 *       {@code |} that no backslash escapes. GitHub splits a table row into cells at each such pipe
 *       before it reads any span, so that span is code in a paragraph and text in a row, and which
 *       of the two a line is depends on the lines around it in ways only GitHub's own parser
 *       settles. The question is not asked: such a span is written as a {@code <code>} element
 *       whose every ASCII character that is no letter, digit or space is a character reference
 *       ({@link #codeElement}). GitHub shows that as the same code in a paragraph, a list item, a
 *       quote, a heading and a table cell, reads nothing inside it, and cuts no cell at it;
 *   <li>every other backtick becomes {@code &#96;} and every other run of three or more tildes is
 *       escaped, so nothing else can open a span or a fence.
 * </ul>
 *
 * <p>Line endings are the one thing code does not keep: a carriage return, alone or before a line
 * feed, ends a line ({@link #block}) and is written as a line feed, in a fenced block too. A span a
 * carriage return divides does not close on its line: its opening run is escaped, and its closing
 * run is paired on the line it is on, or escaped when nothing there closes it.
 *
 * <p>Outside code, an {@code @} that could start a mention is followed by a zero-width space
 * ({@code @&#8203;name}, invisible when rendered), and a {@code <} that could open a tag or a
 * comment becomes {@code &lt;}. An {@code @} directly after a letter or digit, as in an email
 * address, is not a mention and stays.
 *
 * <p>An {@code @} in the path of a web address stays too, since GitHub links the address and reads
 * no mention inside a link, and a guard there would break the address. What counts as an address is
 * kept narrower than what GitHub links ({@link #url}, {@link #angleAutolink}), so that text GitHub
 * does not link is never taken for one.
 */
final class MarkdownProse {

  /** What follows a neutralized {@code @}: a zero-width space, written as an entity. */
  static final String MENTION_GUARD = "&#8203;";

  /** An {@code @} written as a character reference, which renders as one and would notify too. */
  private static final Pattern AT_ENTITY = Pattern.compile("&(?:#0*64|#[xX]0*40|commat);");

  /** What a fence's info string may carry over: a language tag, nothing else. */
  private static final Pattern LANGUAGE_TAG = Pattern.compile("[A-Za-z0-9+#._-]{1,20}");

  /** A line ending GitHub reads besides {@code \n}: a carriage return, alone or before one. */
  private static final Pattern CARRIAGE_RETURN = Pattern.compile("\r\n?");

  /** A bulleted or numbered list item, at any depth. */
  private static final Pattern LIST_ITEM =
      Pattern.compile("^[ \\t]*+(?:[-*+]|\\d{1,9}[.)])(?:[ \\t]|$)");

  /** The columns of indentation that make a line code in markdown, whatever it starts with. */
  private static final int CODE_INDENT = 4;

  /** The indentation read as a quoted line of code when the line cannot be markdown of its own. */
  private static final int QUOTED_INDENT = 2;

  /** The blanks a line of only blanks is made of: such a line ends a paragraph and a table. */
  private static final String BLANKS = " \t";

  /** U+007F, the first of the control characters after the ASCII punctuation. */
  private static final char DELETE = 0x7F;

  /** U+00A0, the first character after the second block of control characters. */
  private static final char FIRST_PRINTABLE_AFTER_CONTROLS = 0xA0;

  /** The zero-width joiner and non-joiner, which some scripts and emoji need between characters. */
  private static final String JOINERS = "\u200C\u200D";

  private static final String CODE_OPEN = "<code>";

  private static final String CODE_CLOSE = "</code>";

  /** What follows an {@code @} in a code element, so no address around it is read as an email. */
  private static final String AFTER_AT = "<span></span>";

  /**
   * A code element exactly as {@link #codeElement} writes one, and nothing else: at least one of a
   * letter, a digit, a space, a character from U+00A0 on, the reference {@link #references} writes
   * for a tab or an ASCII punctuation character (in its one spelling, no leading zero), or the
   * {@code @} reference followed by {@link #AFTER_AT}. An element a text brings along in any other
   * spelling is a tag like any other, since GitHub would read a link or a mention out of it. The
   * one character class is every character but the controls, ASCII punctuation, U+007F to U+009F
   * and the format characters: a letter, a digit, a space or a character from U+00A0 on that is no
   * format character. Of those, only the joiners ({@link #JOINERS}) are taken.
   */
  static final Pattern CODE_ELEMENT =
      Pattern.compile(
          "<code>((?:&#64;<span></span>|&#(?:9|3[3-9]|4[0-7]|5[89]|6[0-3]|9[1-6]|12[3-6]);"
              + "|[\\u200C\\u200D[^\\x00-\\x1F!-/:-@\\[-`{-\\x9F\\p{Cf}]])++)</code>");

  /** A character reference, or what {@link #codeElement} writes after an {@code @}. */
  private static final Pattern REFERENCE = Pattern.compile("&#(\\d{1,3});|<span></span>");

  private MarkdownProse() {}

  /** An open fenced block: its marker, and the nesting to take off each content line. */
  private record Fence(char marker, int length, int indent, int quotes, String language) {}

  /**
   * Multi-line markdown, rewritten as the class comment describes. Every line ending is read as
   * GitHub reads it: a carriage return ends a line too, so text after one is not taken for the rest
   * of the line before it.
   */
  static String block(String text) {
    var out = new ArrayList<String>();
    var content = new ArrayList<String>();
    Fence open = null;
    var lines = CARRIAGE_RETURN.matcher(text).replaceAll("\n").split("\n", -1);
    boolean closed = false;
    for (var line : lines) {
      if (open == null) {
        open = opened(line);
        if (open == null) {
          if (closed && !line.isEmpty()) {
            out.add("");
          }
          out.add(line(line));
        }
        closed = false;
      } else if (closes(line, open)) {
        emit(out, content, open);
        open = null;
        closed = true;
      } else {
        content.add(dedented(line, open));
      }
    }
    if (open != null) {
      // An unclosed block would swallow whatever the bot appends after this text.
      emit(out, content, open);
    }
    return String.join("\n", out);
  }

  /** Whether a pipe no backslash escapes stands in {@code text} from {@code from} to {@code to}. */
  private static boolean splitsCell(String text, int from, int to) {
    for (int i = text.indexOf('|', from); i >= 0 && i < to; i = text.indexOf('|', i + 1)) {
      if (text.charAt(Math.max(0, i - 1)) != '\\') {
        return true;
      }
    }
    return false;
  }

  /**
   * {@code code}, the content of a code span that holds a pipe, as a {@code <code>} element GitHub
   * reads no markdown, mention, reference or address in and cuts no table cell at. As GitHub does
   * for a span, one blank is taken off each end when both ends have one.
   */
  static String codeElement(String code) {
    boolean padded = code.length() > 1 && code.startsWith(" ") && code.endsWith(" ");
    var shown = padded ? code.substring(1, code.length() - 1) : code;
    return CODE_OPEN + references(shown) + CODE_CLOSE;
  }

  /**
   * {@code code} with every ASCII character that is no letter, digit or space written as a
   * character reference, and {@link #AFTER_AT} after each {@code @}. A control character other than
   * a tab shows as nothing and is left out, and so is a format character other than a joiner
   * ({@link #JOINERS}): a direction mark kept in the element would turn the text after it.
   */
  static String references(String code) {
    var sb = new StringBuilder(code.length() + 16);
    for (int i = 0; i < code.length(); i += Character.charCount(code.codePointAt(i))) {
      int c = code.codePointAt(i);
      if (c == '@') {
        sb.append("&#64;").append(AFTER_AT);
      } else if (c == ' '
          || (c < FIRST_PRINTABLE_AFTER_CONTROLS && asciiAlphanumeric((char) c))
          || (c >= FIRST_PRINTABLE_AFTER_CONTROLS && !hiddenFormat(c))) {
        sb.appendCodePoint(c);
      } else if (c == '\t' || (c > ' ' && c < DELETE)) {
        sb.append("&#").append(c).append(';');
      }
    }
    return sb.toString();
  }

  /** Whether {@code c} is a format character other than a joiner ({@link #JOINERS}). */
  private static boolean hiddenFormat(int c) {
    return Character.getType(c) == Character.FORMAT && JOINERS.indexOf(c) < 0;
  }

  /**
   * {@code text} with each code element {@link #codeElement} wrote read back as the code span it
   * was written from, under backticks longer than any run it holds. Only an element {@link
   * #CODE_ELEMENT} accepts, and none inside a backtick span, whose content is code already.
   */
  static String withCodeSpans(String text) {
    var sb = new StringBuilder(text.length());
    var element = CODE_ELEMENT.matcher(text);
    int i = 0;
    while (i < text.length()) {
      int next = i + 1;
      if (text.charAt(i) == '`') {
        int end = runEnd(text, i);
        int close = closingRun(text, end, end - i);
        next = close < 0 ? end : close + end - i;
        sb.append(text, i, next);
      } else if (text.startsWith(CODE_OPEN, i) && element.region(i, text.length()).lookingAt()) {
        next = element.end();
        sb.append(span(decoded(element.group(1))));
      } else {
        sb.append(text.charAt(i));
      }
      i = next;
    }
    return sb.toString();
  }

  /** The code a code element's content was written from. */
  private static String decoded(String content) {
    return REFERENCE
        .matcher(content)
        .replaceAll(
            r ->
                Matcher.quoteReplacement(
                    r.group(1) == null ? "" : String.valueOf((char) Integer.parseInt(r.group(1)))));
  }

  /**
   * {@code text} with every indented code block rewritten as a fenced one, so it stays code
   * wherever it is nested and {@link #block} keeps it byte for byte.
   *
   * <p>Line endings are read as {@link #block} reads them and written as line feeds. A block starts
   * at the start of the text or after a blank line, outside a fence and a list, on a line indented
   * by four columns, or by two when the line is not a list item, a quote or a table row: models
   * quote code with two spaces too, which markdown alone would fold into running text. It runs
   * while lines stay indented by two, and loses the indentation those lines share. A block quoted
   * at only two columns therefore ends at a line that reads as a list item, a quote or a table row,
   * such as a diff line starting with {@code -}; that is the price of keeping nested lists and
   * quotes as markdown.
   */
  static String fenceIndentedCode(String text) {
    // A carriage return ends a line here as in block: a line it ends is not text before it.
    var lines = CARRIAGE_RETURN.matcher(text).replaceAll("\n").split("\n", -1);
    var reader = new IndentedCode(new ArrayList<>(lines.length));
    int i = 0;
    while (i < lines.length) {
      i = reader.take(lines, i);
    }
    return String.join("\n", reader.out);
  }

  /** What {@link #fenceIndentedCode} knows of the lines it has read. */
  private static final class IndentedCode {
    private final List<String> out;
    private Fence open;
    private boolean inList;
    private boolean afterBlank = true;

    IndentedCode(List<String> out) {
      this.out = out;
    }

    /** Reads the line at {@code i}, or the indented block that starts there; the index after. */
    int take(String[] lines, int i) {
      var line = lines[i];
      int next = i + 1;
      if (open != null) {
        open = closes(line, open) ? null : open;
        out.add(line);
      } else if (blank(line)) {
        out.add(line);
      } else {
        open = opened(line);
        next = prose(lines, i);
      }
      afterBlank = open == null && blank(line);
      return next;
    }

    /** A line outside a fence that is not blank: the start of an indented block, or itself. */
    private int prose(String[] lines, int i) {
      var line = lines[i];
      if (open == null && afterBlank && !inList && startsCode(line)) {
        int end = codeEnd(lines, i);
        emitDedented(out, List.of(lines).subList(i, end));
        return end;
      }
      boolean ends = afterBlank && columns(line) < QUOTED_INDENT;
      inList = LIST_ITEM.matcher(line).find() || (inList && !ends);
      out.add(line);
      return i + 1;
    }

    /** The index after the last indented line of the block that starts at {@code from}. */
    private static int codeEnd(String[] lines, int from) {
      int end = from + 1;
      for (int i = end; i < lines.length && (blank(lines[i]) || startsCode(lines[i])); i++) {
        if (!blank(lines[i])) {
          end = i + 1;
        }
      }
      return end;
    }

    private static void emitDedented(List<String> out, List<String> block) {
      int shared =
          block.stream()
              .filter(line -> !blank(line))
              .mapToInt(IndentedCode::columns)
              .min()
              .orElse(0);
      var content = new ArrayList<String>(block.size());
      for (var line : block) {
        content.add(outdented(line, shared));
      }
      emit(out, content, new Fence('`', 3, 0, 0, ""));
    }

    private static boolean startsCode(String line) {
      int columns = columns(line);
      if (columns >= CODE_INDENT) {
        return true;
      }
      var rest = line.substring(blanksEnd(line, 0));
      return columns >= QUOTED_INDENT
          && !LIST_ITEM.matcher(line).find()
          && !rest.startsWith(">")
          && !rest.startsWith("|");
    }

    /** The width of a line's indentation, a tab counting as four. */
    private static int columns(String line) {
      int columns = 0;
      int end = blanksEnd(line, 0);
      for (int i = 0; i < end; i++) {
        columns += width(line.charAt(i));
      }
      return columns;
    }

    private static int width(char blank) {
      return blank == '\t' ? CODE_INDENT : 1;
    }

    /**
     * {@code line} without its first {@code columns} columns of indentation. A tab that reaches
     * past them leaves the rest as spaces.
     */
    private static String outdented(String line, int columns) {
      int removed = 0;
      int i = 0;
      for (int end = blanksEnd(line, 0); i < end && removed < columns; i++) {
        removed += width(line.charAt(i));
      }
      return " ".repeat(Math.max(0, removed - columns)) + line.substring(i);
    }
  }

  /**
   * Whether {@code line} is blank as GitHub reads one: nothing but spaces and tabs. A line holding
   * any other character, a wide space or a form feed included, is a line of text there.
   */
  private static boolean blank(String line) {
    return blanksEnd(line, 0) == line.length();
  }

  /**
   * The fence {@code line} opens, or {@code null}. What stands before the fence on its line is
   * nesting only (indentation, quote markers, a list marker) and is not posted.
   */
  private static Fence opened(String line) {
    int at = nestingEnd(line);
    if (at >= line.length() || (line.charAt(at) != '`' && line.charAt(at) != '~')) {
      return null;
    }
    char marker = line.charAt(at);
    int end = runEnd(line, at);
    var info = line.substring(end).strip();
    // A backtick fence cannot carry a backtick in its info string: that line is a code span.
    if (end - at < 3 || (marker == '`' && info.indexOf('`') >= 0)) {
      return null;
    }
    var prefix = line.substring(0, at);
    // Content lines sit at least as deep as the fence did: under its indentation, its quote
    // markers, and the width of a list marker it shared a line with.
    int quotes = (int) prefix.chars().filter(c -> c == '>').count();
    return new Fence(marker, end - at, at - quotes, quotes, language(info));
  }

  /**
   * The language tag of an info string, or none. {@code suggestion} is not a language: on a review
   * comment it makes the block a change a reader can commit with one click, which only the bot's
   * own suggestion block may be.
   */
  private static String language(String info) {
    var first = info.split("\\s", 2)[0];
    if (!LANGUAGE_TAG.matcher(first).matches()
        || first.toLowerCase(Locale.ROOT).startsWith("suggestion")) {
      return "";
    }
    return first;
  }

  /**
   * The end of the longest prefix of {@code line} read as nesting: indentation and quote markers,
   * one list marker followed by a blank, then more of the first.
   */
  private static int nestingEnd(String line) {
    int i = quotesEnd(line, 0);
    return quotesEnd(line, listMarkerEnd(line, i));
  }

  private static int quotesEnd(String line, int from) {
    return runOf(line, from, " \t>");
  }

  private static int blanksEnd(String line, int from) {
    return runOf(line, from, BLANKS);
  }

  /** The end of the run of characters of {@code set} that starts at {@code from}. */
  private static int runOf(String line, int from, String set) {
    int i = from;
    while (i < line.length() && set.indexOf(line.charAt(i)) >= 0) {
      i++;
    }
    return i;
  }

  /** The end of a bullet or numbered marker at {@code from} and its blanks, else {@code from}. */
  private static int listMarkerEnd(String line, int from) {
    int i = digitsEnd(line, from);
    int digits = i - from;
    // A number of up to nine digits takes "." or ")"; without a number, a bullet stands there.
    var markers = digits == 0 ? "-*+" : ".)";
    if (digits > 9 || i >= line.length() || markers.indexOf(line.charAt(i)) < 0) {
      return from;
    }
    int blanks = blanksEnd(line, i + 1);
    return blanks > i + 1 ? blanks : from;
  }

  private static boolean closes(String line, Fence open) {
    var rest = stripNesting(line);
    int end = runEnd(rest, 0);
    return !rest.isEmpty()
        && rest.charAt(0) == open.marker()
        && end >= open.length()
        && blank(rest.substring(end));
  }

  private static String stripNesting(String line) {
    return line.substring(quotesEnd(line, 0));
  }

  /** A content line without the quote markers and indentation its fence was opened under. */
  private static String dedented(String line, Fence open) {
    int i = 0;
    int indent = 0;
    int quotes = 0;
    while (i < line.length()) {
      char c = line.charAt(i);
      if ((c == ' ' || c == '\t') && indent < open.indent()) {
        indent++;
      } else if (c == '>' && quotes < open.quotes()) {
        quotes++;
      } else {
        break;
      }
      i++;
    }
    return line.substring(i);
  }

  private static void emit(List<String> out, List<String> content, Fence open) {
    var body = String.join("\n", content);
    var fence = MarkdownSafe.fenceFor(body);
    if (!out.isEmpty() && !out.get(out.size() - 1).isEmpty()) {
      // An empty line, whatever the line above holds: only spaces and tabs make a line blank to
      // GitHub, and a fence under a line of text can be read as part of it.
      out.add("");
    }
    out.add(fence + open.language());
    out.addAll(content);
    out.add(fence);
    content.clear();
  }

  /** {@code code} as a backtick span: under a run longer than any it holds, padded if it must. */
  private static String span(String code) {
    int longest = 0;
    for (int i = code.indexOf('`'); i >= 0; i = code.indexOf('`', runEnd(code, i))) {
      longest = Math.max(longest, runEnd(code, i) - i);
    }
    var fence = "`".repeat(longest + 1);
    var pad = code.startsWith("`") || code.endsWith("`") ? " " : "";
    return fence + pad + code + pad + fence;
  }

  /**
   * One line of prose: its one-line code spans kept, as backtick spans or, when they hold a pipe,
   * as code elements, and everything else neutralized.
   */
  static String line(String text) {
    var sb = new StringBuilder(text.length() + 16);
    int i = 0;
    while (i < text.length()) {
      char c = text.charAt(i);
      if (c == '\\' && i + 1 < text.length()) {
        i = escaped(text, i, sb);
      } else if (c == '`') {
        i = backticks(text, i, sb);
      } else if (c == '~') {
        i = tildes(text, i, sb);
      } else if (c == '<') {
        i = angle(text, i, sb);
      } else {
        i = plain(text, i, sb);
      }
    }
    return sb.toString();
  }

  /**
   * A {@code <}: an address in angle brackets or a code element of this class's own writing kept
   * whole, a tag opener escaped, or itself.
   */
  private static int angle(String text, int i, StringBuilder sb) {
    int end = angleAutolink(text, i);
    if (end < 0 && text.startsWith(CODE_OPEN, i)) {
      var element = CODE_ELEMENT.matcher(text).region(i, text.length());
      end = element.lookingAt() ? element.end() : -1;
    }
    if (end > 0) {
      sb.append(text, i, end);
      return end;
    }
    sb.append(opensTag(text, i) ? "&lt;" : "<");
    return i + 1;
  }

  /**
   * Text that is neither code nor markup: an address, an {@code @} in either spelling, or itself.
   */
  private static int plain(String text, int i, StringBuilder sb) {
    char c = text.charAt(i);
    if (c == '&') {
      return ampersand(text, i, sb);
    }
    if (c == '@') {
      at(text, i, i + 1, sb);
      return i + 1;
    }
    if (c == 'h' || c == 'H') {
      int end = url(text, i, sb);
      if (end > 0) {
        return end;
      }
    }
    sb.append(c);
    return i + 1;
  }

  /**
   * Writes the web address that starts at {@code i} and returns its end, or -1 when none starts
   * there. An {@code @} right after a {@code /} of its path is written as it is.
   *
   * <p>GitHub links more than this accepts, and that is the point: whatever this takes for an
   * address, GitHub links at least as far, so the {@code @} is inside the link. It must
   *
   * <ul>
   *   <li>start a line or follow a blank or a {@code (}, which is also where a markdown link's
   *       destination starts;
   *   <li>open with {@code http://} or {@code https://} and a host of letters, digits and hyphens
   *       with at least one dot, optionally a port, then a {@code /};
   *   <li>hold only letters, digits and {@code / . % + = ? # @ : -} from there on. It ends at the
   *       first other character: a blank, a {@code )}, a quote, and also {@code _ * ~ & $}, which
   *       emphasis, strikethrough, an entity or math could split the link at, leaving what follows
   *       as text.
   * </ul>
   *
   * A {@code www.} address without a scheme is not one, and neither is the text of a link.
   */
  private static int url(String text, int i, StringBuilder sb) {
    if (i > 0 && text.charAt(i - 1) != '(' && !Character.isWhitespace(text.charAt(i - 1))) {
      return -1;
    }
    int path = pathStart(text, i);
    if (path < 0) {
      return -1;
    }
    sb.append(text, i, path);
    int end = path;
    while (end < text.length() && pathCharacter(text.charAt(end), false)) {
      char c = text.charAt(end);
      if (c == '@' && text.charAt(end - 1) != '/') {
        at(text, end, end + 1, sb);
      } else {
        sb.append(c);
      }
      end++;
    }
    return end;
  }

  /**
   * The end of {@code <http://…>} or {@code <https://…>} opening at {@code i}, or -1. Markdown
   * reads the whole of it as one link and nothing inside it as markup, so it is kept as written; it
   * is not a tag, since no tag name holds a colon. The address has a host and a path as {@link
   * #url} asks, may also hold {@code _ ~ & , ; ! $ ' ( ) *}, and must close on the same line.
   */
  private static int angleAutolink(String text, int i) {
    int end = pathStart(text, i + 1);
    if (end < 0) {
      return -1;
    }
    while (end < text.length() && pathCharacter(text.charAt(end), true)) {
      end++;
    }
    return text.startsWith(">", end) ? end + 1 : -1;
  }

  /**
   * Where the path of the address at {@code i} starts, just after the {@code /} that follows its
   * host, or -1 when no {@code http(s)://host/} is there.
   */
  private static int pathStart(String text, int i) {
    int host = schemeEnd(text, i);
    if (host < 0) {
      return -1;
    }
    int end = hostEnd(text, host);
    if (end < 0) {
      return -1;
    }
    if (text.startsWith(":", end)) {
      end = digitsEnd(text, end + 1);
    }
    return text.startsWith("/", end) ? end + 1 : -1;
  }

  /** The end of {@code http://} or {@code https://} at {@code i}, in either case, or -1. */
  private static int schemeEnd(String text, int i) {
    if (!text.regionMatches(true, i, "http", 0, 4)) {
      return -1;
    }
    int at = text.regionMatches(true, i + 4, "s", 0, 1) ? i + 5 : i + 4;
    return text.startsWith("://", at) ? at + 3 : -1;
  }

  /**
   * The end of the host at {@code from}: two or more labels of letters, digits and hyphens with a
   * dot between each, or -1. A dot with no label on either side of it is no host.
   */
  private static int hostEnd(String text, int from) {
    int labels = 0;
    int end = from;
    boolean dot;
    do {
      int start = end;
      end = labelEnd(text, start);
      if (end == start) {
        return -1;
      }
      labels++;
      dot = text.startsWith(".", end);
      end += dot ? 1 : 0;
    } while (dot);
    return labels > 1 ? end : -1;
  }

  private static int labelEnd(String text, int from) {
    int end = from;
    while (end < text.length()
        && (asciiAlphanumeric(text.charAt(end)) || text.charAt(end) == '-')) {
      end++;
    }
    return end;
  }

  private static int digitsEnd(String text, int from) {
    int end = from;
    while (end < text.length() && asciiDigit(text.charAt(end))) {
      end++;
    }
    return end;
  }

  /**
   * Whether {@code c} may stand in the path of an address: a letter, a digit, punctuation no inline
   * markdown can split a link at, or, inside angle brackets where nothing can, a little more.
   */
  private static boolean pathCharacter(char c, boolean bracketed) {
    if (asciiAlphanumeric(c)) {
      return true;
    }
    return switch (c) {
      case '/', '.', '%', '+', '=', '?', '#', '@', ':', '-' -> true;
      case '_', '~', '&', ',', ';', '!', '$', '\'', '(', ')', '*' -> bracketed;
      default -> false;
    };
  }

  /**
   * A backslash escape. An escaped backtick or {@code <} is written as its entity, so the result
   * does not depend on the backslash surviving a later escape pass; an escaped backslash is kept
   * whole, so the character after it is read on its own.
   */
  private static int escaped(String text, int i, StringBuilder sb) {
    char next = text.charAt(i + 1);
    if (next == '`') {
      sb.append("&#96;");
      return i + 2;
    }
    if (next == '<') {
      sb.append("&lt;");
      return i + 2;
    }
    if (next == '\\') {
      sb.append("\\\\");
      return i + 2;
    }
    sb.append('\\');
    return i + 1;
  }

  /**
   * A backtick run: a code span when the same run closes it on this line, else literal. A span
   * holding a {@code |} that no backslash escapes is written as a code element.
   */
  private static int backticks(String text, int i, StringBuilder sb) {
    int end = runEnd(text, i);
    int length = end - i;
    int close = closingRun(text, end, length);
    if (close < 0) {
      sb.append("&#96;".repeat(length));
      return end;
    }
    if (splitsCell(text, end, close)) {
      sb.append(codeElement(text.substring(end, close)));
    } else {
      sb.append(text, i, close + length);
    }
    return close + length;
  }

  /** Where the next run of exactly {@code length} backticks starts from {@code from} on, or -1. */
  private static int closingRun(String text, int from, int length) {
    int close = text.indexOf('`', from);
    while (close >= 0) {
      int closeEnd = runEnd(text, close);
      if (closeEnd - close == length) {
        return close;
      }
      close = text.indexOf('`', closeEnd);
    }
    return -1;
  }

  /** A run of three or more tildes could open a fence; shorter runs are strikethrough. */
  private static int tildes(String text, int i, StringBuilder sb) {
    int end = runEnd(text, i);
    sb.append((end - i >= 3 ? "\\~" : "~").repeat(end - i));
    return end;
  }

  /** Whether the {@code <} at {@code i} could open a tag, a comment or a declaration. */
  private static boolean opensTag(String text, int i) {
    if (i + 1 >= text.length()) {
      return false;
    }
    char next = text.charAt(i + 1);
    return asciiLetter(next) || next == '/' || next == '!' || next == '?';
  }

  /** An {@code @} written as a character reference is read as the {@code @} it renders as. */
  private static int ampersand(String text, int i, StringBuilder sb) {
    var entity = AT_ENTITY.matcher(text).region(i, text.length());
    if (entity.lookingAt()) {
      at(text, i, entity.end(), sb);
      return entity.end();
    }
    sb.append('&');
    return i + 1;
  }

  /**
   * Writes the {@code @} that starts at {@code i} and ends before {@code after}, guarded unless a
   * letter or digit comes directly before it (an email address, which GitHub does not read as a
   * mention) or the guard is already there.
   */
  private static void at(String text, int i, int after, StringBuilder sb) {
    sb.append('@');
    boolean afterWord = i > 0 && asciiAlphanumeric(text.charAt(i - 1));
    if (!afterWord && !text.startsWith(MENTION_GUARD, after)) {
      sb.append(MENTION_GUARD);
    }
  }

  /**
   * {@code text} with every possible mention guarded and nothing else changed. An address is read
   * as {@link #url} reads it; one in angle brackets is not kept, since the caller escapes the
   * bracket.
   */
  static String mentions(String text) {
    var sb = new StringBuilder(text.length() + 16);
    int i = 0;
    while (i < text.length()) {
      i = plain(text, i, sb);
    }
    return sb.toString();
  }

  private static int runEnd(String text, int at) {
    if (at >= text.length()) {
      return at;
    }
    char marker = text.charAt(at);
    int end = at;
    while (end < text.length() && text.charAt(end) == marker) {
      end++;
    }
    return end;
  }

  private static boolean asciiLetter(char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
  }

  private static boolean asciiDigit(char c) {
    return c >= '0' && c <= '9';
  }

  private static boolean asciiAlphanumeric(char c) {
    return asciiLetter(c) || asciiDigit(c);
  }
}
