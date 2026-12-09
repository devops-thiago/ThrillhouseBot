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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** #1701: a pull request's text with its markup read as GitHub shows it. */
class MarkupTextTest {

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
   * A tag's attributes, a link's text and its destination may each go on over one line ending, as
   * CommonMark reads them; two line endings end the attempt.
   */
  @Test
  void markupMayGoOnOverOneLineEnding() {
    assertEquals("dated  2026 ", MarkupText.shown("dated <span\nclass=\"d\">2026</span>"));
    assertEquals("dated  2026 ", MarkupText.shown("dated <b\n>2026</b>"));
    assertEquals("see\ndated  2026", MarkupText.shown("[see\ndated](https://x.io/n) 2026"));
    assertEquals("dated  x", MarkupText.shown("[dated](url\n) x"));
    assertEquals("[a\nb\nc](url)", MarkupText.shown("[a\nb\nc](url)"));
    assertEquals("[a](b\nc\nd)", MarkupText.shown("[a](b\nc\nd)"));
  }

  /** What opens no comment, tag or reference GitHub decodes stays as written. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "a <b\nc\nd> e",
        "a <b\n\nc> d",
        "a <1> b",
        "a <é> b",
        "a <_x> b",
        "a <!x> b",
        "a <",
        "a <b",
        "caf&eacute;",
        "&#; &#x; &#xZZ;",
        "&#12345678; &#x110000;",
        "& b &",
        "&averylongname;",
        "[dated] 2026",
        "[dated] (url)",
        "[dated]\n(url)",
        "[dated](no close",
        "[dated][notes",
        "[a [b] c](url)",
        "[dated",
        "[dated]",
      })
  void whatOpensNoMarkupStaysAsWritten(String written) {
    assertEquals(written, MarkupText.shown(written));
  }
}
