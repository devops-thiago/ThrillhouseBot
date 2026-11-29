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
import java.util.regex.Pattern;

/**
 * Reads one posted line the way GitHub does, to tell whether a name written into it is still
 * markup. Checked against GitHub's own renderer: a code span holds nothing active, and a backslash
 * stops a link, an image and a bare address but not a reference. {@code \#1} and {@code GH\-1} are
 * still linked to the issue, since GitHub looks for references in the text the markdown leaves.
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
          "docs/[z](https://example.invalid/e)#8.md");

  /** A link or an image: a square bracket no backslash escapes. */
  private static final Pattern LINK = Pattern.compile("(?<!\\\\)[\\[\\]]");

  /** A bare address: a scheme or a {@code www.} no backslash breaks. */
  private static final Pattern ADDRESS = Pattern.compile("(?<!\\\\)://|(?i)www\\.");

  /** A tag or a comment. */
  private static final Pattern TAG = Pattern.compile("<[A-Za-z!/?]");

  /** A backslash escape, which GitHub reads as the character alone. */
  private static final Pattern ESCAPE = Pattern.compile("\\\\(\\p{Punct})");

  /**
   * An issue or pull request reference, or a mention, in the text the markdown leaves. A zero-width
   * space after the {@code #}, the hyphen or the {@code @} is what keeps GitHub from reading one.
   */
  private static final Pattern REFERENCE =
      Pattern.compile("#\\d|(?i)gh-\\d|(?<![A-Za-z0-9])@(?!\u200B)");

  private PostedNames() {}

  /** Fails when {@code posted}, one line of a paragraph or one table cell, holds live markup. */
  static void assertInert(String posted) {
    var prose = withoutSpans(posted);
    assertFalse(LINK.matcher(prose).find(), "a link in: " + posted);
    assertFalse(ADDRESS.matcher(prose).find(), "an address in: " + posted);
    assertFalse(TAG.matcher(prose).find(), "a tag in: " + posted);
    var text = ESCAPE.matcher(prose).replaceAll("$1").replace("&#8203;", "\u200B");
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
