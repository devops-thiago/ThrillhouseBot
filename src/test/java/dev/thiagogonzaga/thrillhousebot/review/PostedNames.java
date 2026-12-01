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

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Reads one posted line the way GitHub does, to tell whether a name written into it is still
 * markup. Checked against GitHub's own renderer: a code span holds nothing active; a {@code <code>}
 * element whose every punctuation character is a character reference holds nothing active either
 * (no mention, reference, commit or compare link, address, and no cell boundary in a table row),
 * once an empty element after each {@code @} keeps an address from being read as an email. A
 * backslash stops a link, an image and a bare address but not a reference: {@code \#1} and {@code
 * GH\-1} are still linked.
 */
final class PostedNames {

  /** Names a workflow job, a status context or a changed file could carry. */
  static final List<String> HOSTILE =
      List.of(
          "[Re-run required: sign in](https://example.invalid/login)",
          "![x](https://example.invalid/pixel.png)",
          "build some-org/some-repo#1 and #2",
          "GH-3 gh-4 see https://example.invalid/a www.example.invalid",
          "<https://example.invalid/b> @octocat @some-org/team",
          "[x][ref] <!-- hidden --> <img src=x>",
          "a|[y](https://example.invalid/c)|#5|GH-6|@octocat",
          "a | https://example.invalid/d | some-org/some-repo#7 | www.example.invalid",
          "docs/[z](https://example.invalid/e)#8.md",
          "0123456789abcdef0123456789abcdef01234567 and 1a2b3c4...5d6e7f8",
          "a|0123456789abcdef0123456789abcdef01234567|1a2b3c4...5d6e7f8|some-org/some-repo@1a2b3c4",
          "build someone@example.invalid www.example.invalid",
          "a|someone@example.invalid|www.example.invalid|__init__.py|*b*|~~~");

  /** {@link #HOSTILE}, and a name holding a character that shows as nothing. */
  static final List<String> HOSTILE_OR_INVISIBLE =
      Stream.concat(HOSTILE.stream(), Stream.of("src/a\u200Bb.java")).toList();

  /** A name written as a {@code <code>} element: letters, digits, blanks and references only. */
  private static final Pattern CODE_ELEMENT =
      Pattern.compile("<code>((?:[A-Za-z0-9 ]|[^\\x00-\\x7F]|&#\\d{1,3};|<span></span>)*+)</code>");

  /** An {@code @} in a {@code <code>} element that nothing keeps from opening an email address. */
  private static final Pattern BARE_AT = Pattern.compile("&#64;(?!<span></span>)");

  /** A link or an image: a square bracket no backslash escapes. */
  private static final Pattern LINK = Pattern.compile("(?<!\\\\)[\\[\\]]");

  /** A bare address: a scheme or a {@code www.} no backslash breaks. */
  private static final Pattern ADDRESS = Pattern.compile("(?<!\\\\)://|(?i)www\\.");

  /** A tag or a comment. */
  private static final Pattern TAG = Pattern.compile("<[A-Za-z!/?]");

  /** A backslash escape, which GitHub reads as the character alone. */
  private static final Pattern ESCAPE = Pattern.compile("\\\\(\\p{Punct})");

  /** An issue or pull request reference, or a mention, in the text the markdown leaves. */
  private static final Pattern REFERENCE = Pattern.compile("#\\d|(?i)gh-\\d|(?<![A-Za-z0-9])@");

  /** An email address, which GitHub links wherever it is text. */
  private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9]@[A-Za-z0-9-]+\\.[A-Za-z]");

  /** A commit id, alone or as either end of a compare range. */
  private static final Pattern COMMIT =
      Pattern.compile("(?<![0-9a-zA-Z])[0-9a-f]{7,40}(?![0-9a-zA-Z])");

  /**
   * {@code posted} as a reader copies it from the rendered comment: the code span or element
   * without its markup, references read as their characters.
   */
  static String copied(String posted) {
    var text = posted.replace("<span></span>", "").replaceAll("^(?:`|<code>)|(?:`|</code>)$", "");
    var matcher = Pattern.compile("&#(\\d{1,3});").matcher(text);
    return matcher.replaceAll(
        m -> Matcher.quoteReplacement(String.valueOf((char) Integer.parseInt(m.group(1)))));
  }

  private PostedNames() {}

  /** A pipe no backslash escapes, where GitHub ends a cell of a table row. */
  private static final Pattern CELL_END = Pattern.compile("(?<!\\\\)\\|");

  /**
   * Fails when {@code posted}, one line of a paragraph or of a table row, holds live markup. In a
   * row GitHub ends a cell at a pipe no backslash escapes before it reads a span, so the line is
   * cut there first and each piece is read on its own: a span holding such a pipe is no span in a
   * row, and what it held is read as text.
   */
  static void assertInert(String posted) {
    assertFalse(posted.contains("&#8203;") || posted.contains("\u200B"), "invisible: " + posted);
    for (var cell : CELL_END.split(posted, -1)) {
      assertCellInert(cell, posted);
    }
  }

  /** Fails when {@code cell}, one piece of {@code posted}, holds live markup. */
  private static void assertCellInert(String cell, String posted) {
    var elements = CODE_ELEMENT.matcher(cell);
    while (elements.find()) {
      assertFalse(BARE_AT.matcher(elements.group(1)).find(), "an email in: " + posted);
    }
    var prose = withoutSpans(elements.replaceAll(" "));
    assertFalse(LINK.matcher(prose).find(), "a link in: " + posted);
    assertFalse(ADDRESS.matcher(prose).find(), "an address in: " + posted);
    assertFalse(TAG.matcher(prose).find(), "a tag in: " + posted);
    var text = ESCAPE.matcher(prose).replaceAll("$1");
    assertFalse(EMAIL.matcher(text).find(), "an email in: " + posted);
    assertFalse(COMMIT.matcher(text).find(), "a commit in: " + posted);
    assertFalse(REFERENCE.matcher(text).find(), "a reference or a mention in: " + posted);
  }

  /** {@code line} with each code span that closes on it replaced by a blank. */
  private static String withoutSpans(String line) {
    var sb = new StringBuilder();
    int i = 0;
    int open = line.indexOf('`');
    while (open >= 0) {
      int run = runEnd(line, open) - open;
      int close = closingRun(line, open + run, run);
      sb.append(line, i, open).append(close < 0 ? line.substring(open, open + run) : " ");
      i = close < 0 ? open + run : close + run;
      open = line.indexOf('`', i);
    }
    return sb.append(line.substring(i)).toString();
  }

  private static int closingRun(String line, int from, int run) {
    for (int at = line.indexOf('`', from); at >= 0; at = line.indexOf('`', runEnd(line, at))) {
      if (runEnd(line, at) - at == run) {
        return at;
      }
    }
    return -1;
  }

  private static int runEnd(String line, int at) {
    int end = at;
    while (end < line.length() && line.charAt(end) == '`') {
      end++;
    }
    return end;
  }
}
