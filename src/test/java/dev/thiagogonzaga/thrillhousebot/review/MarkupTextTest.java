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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** #1701: a pull request's text with its markup read as GitHub shows it. */
class MarkupTextTest {

  /** Characters in each text the speed test reads, ten times what the claims check's own reads. */
  private static final int LARGE_TEXT = 4_000_000;

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '`',
      value = {
        "dated <b>2026-12-04</b>      | `dated  2026-12-04 `",
        "a </p> b                     | `a   b`",
        "a <!-- x --> b               | `a   b`",
        "a <!-- never closed          | `a  `",
        "x<y and y>z                  | `x z`",
        "a&nbsp;b                     | `a b`",
        "&amp; &lt;b&gt; &quot;&apos; | `& <b> \"'`",
        "&#50;026 &#x41;&#X42;        | `2026 AB`",
        "[dated](https://example.com/notes) 2026 | `dated  2026`",
        "[dated][notes] 2026          | `dated  2026`",
        "[dated][] 2026               | `dated  2026`",
        "dated ![2026](https://x.io/d.png) | `dated !2026 `",
        "[a <b>x</b>](url) b          | `a  x   b`",
      })
  void commentsAndTagsLeaveABlankAndReferencesAreDecoded(String written, String shown) {
    assertEquals(shown, MarkupText.shown(written));
  }

  /**
   * A tag may go on over a line ending in each blank between its parts and in each quoted value,
   * and a link's text and its destination each over one line ending; two line endings in one blank
   * or one value end a tag, and two anywhere in its brackets end a link.
   */
  @Test
  void markupMayGoOnOverOneLineEnding() {
    assertEquals("dated  2026 ", MarkupText.shown("dated <span\nclass=\"d\">2026</span>"));
    assertEquals("a   e", MarkupText.shown("a <b\nc\nd> e"));
    assertEquals("a   f", MarkupText.shown("a <b c=\"d\ne\"> f"));
    assertEquals("see\ndated  2026", MarkupText.shown("[see\ndated](https://x.io/n) 2026"));
    assertEquals("dated  x", MarkupText.shown("[dated](url\n) x"));
    assertEquals("[a](b\nc\nd)", MarkupText.shown("[a](b\nc\nd)"));
  }

  /**
   * A tag is read only as CommonMark's grammar reads one: a name, attributes named {@code
   * [A-Za-z_:][A-Za-z0-9_.:-]*} with an optional value, whitespace of at most one line ending
   * between them, an optional {@code /}, then {@code >}. A {@code <} in prose that breaks it is no
   * tag, so the text after it stays.
   */
  @Test
  void aTagIsReadOnlyAsCommonMarkGrammarReadsOne() {
    assertEquals(
        "attempts<max\ndated 2026 and delay>0",
        MarkupText.shown("attempts<max\ndated&nbsp;2026 and delay>0"));
    assertEquals(
        "while n<max\nRelease dated 2026, delay>0",
        MarkupText.shown("while n<max\nRelease dated&nbsp;2026, delay>0"));
    assertEquals("a   j", MarkupText.shown("a <b c=d e=\"f\" g='h' i> j"));
    assertEquals("a   e", MarkupText.shown("a <b c = \"d\"> e"));
    assertEquals("a   d", MarkupText.shown("a <x-y1 z_.:-0=\"\"> d"));
    assertEquals("a   e", MarkupText.shown("a <b _c :d> e"));
    assertEquals("a   d", MarkupText.shown("a <b\tc> d"));
    assertEquals("a   c", MarkupText.shown("a <b/> c"));
    assertEquals("a   d", MarkupText.shown("a <b c /> d"));
    assertEquals("a   c", MarkupText.shown("a </b > c"));
    assertEquals("dated  2026 ", MarkupText.shown("dated <span\r\nclass=\"d\">2026</span>"));
  }

  /**
   * Markup is read in one pass: each text, markup from end to end that never closes, is read in
   * about 50 ms, a hundredth of the bound, where a scan that ran on to the end of the text from
   * each bracket or tag would take minutes.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {"[", "[a](", "[a][", "[a\n", "[a\nb](", "<a", "<a ", "<b x=\"", "<span\n", "&#x4"})
  void readingMarkupStaysLinear(String unit) {
    var text = unit.repeat(LARGE_TEXT / unit.length());
    assertTimeoutPreemptively(Duration.ofSeconds(5), () -> MarkupText.shown(text));
  }

  /**
   * The stated limits (AGENTS.md, #1701): GitHub reads each of these otherwise than here, so a
   * passage written across one is looked up as it is shown below.
   */
  @Test
  void theFormsReadOtherwiseThanGitHubReadsThemAreTheStatedLimits() {
    // A link's text over two line endings or more.
    assertEquals("[a\nb\nc](url)", MarkupText.shown("[a\nb\nc](url)"));
    // Brackets inside a link's text.
    assertEquals("[a [b] c](url)", MarkupText.shown("[a [b] c](url)"));
    // A '[' inside a link destination.
    assertEquals("[a](https://x.io/a[1])", MarkupText.shown("[a](https://x.io/a[1])"));
    // A line ending on each side of a destination.
    assertEquals("[a](\nurl\n)", MarkupText.shown("[a](\nurl\n)"));
    // Text GitHub shows as "[x]" then a link: read as a reference link.
    assertEquals("x (url)", MarkupText.shown("[x][dated](url)"));
    // A named reference other than the six read here.
    for (var name : List.of("ensp", "emsp", "thinsp", "ndash", "mdash", "eacute")) {
      assertEquals("a&" + name + ";b", MarkupText.shown("a&" + name + ";b"));
    }
    // A '<' inside a quoted attribute value.
    assertEquals("a <b c=\"d<e\"> f", MarkupText.shown("a <b c=\"d<e\"> f"));
    // A declaration, which CommonMark reads as HTML.
    assertEquals("a <!DOCTYPE html> b", MarkupText.shown("a <!DOCTYPE html> b"));
    assertEquals("a <!x> b", MarkupText.shown("a <!x> b"));
    // A '>' that starts a line, which opens a block quote on GitHub, read here as closing a tag.
    assertEquals("dated  2026 ", MarkupText.shown("dated <b\n>2026</b>"));
    // A quoted value over three lines or more: no tag here.
    assertEquals("a <b c=\"d\ne\nf\"> g", MarkupText.shown("a <b c=\"d\ne\nf\"> g"));
    // A quoted value whose second line opens a block quote on GitHub, read here as one tag.
    assertEquals("dated  2026 ", MarkupText.shown("dated <span title=\"x\n> y\">2026</span>"));
    // A tag in a code span, read as one.
    assertEquals("Fixes ` ` b", MarkupText.shown("Fixes `<img alt=\"` a\n`\">` b"));
  }

  /** What opens no comment, tag or reference GitHub decodes stays as written. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "a <b\n\nc> d",
        "a <b c=\"d\"e> f",
        "a </b/> c",
        "a <my_tag> b",
        "a <b 1c> d",
        "a <b c=d=e> f",
        "a <b c=> d",
        "a <b c d=`e`> f",
        "a <b c/d> e",
        "a </b c> d",
        "a <b\n\n> c",
        "a <b c=\"d\n \ne\"> f",
        "a <b c=\"d",
        "a <b c=",
        "a <b c",
        "a <b ",
        "a <1> b",
        "a <é> b",
        "a <_x> b",
        "a <",
        "a <b",
        "&#; &#x; &#xZZ;",
        "&#12345678; &#x110000;",
        "&#٥; &#x٤; &#５;",
        "& b &",
        "&averylongname;",
        "[dated] 2026",
        "[dated] (url)",
        "[dated]\n(url)",
        "[dated](no close",
        "[dated][notes",
        "[dated",
        "[dated]",
      })
  void whatOpensNoMarkupStaysAsWritten(String written) {
    assertEquals(written, MarkupText.shown(written));
  }
}
