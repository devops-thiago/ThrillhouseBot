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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.opentest4j.AssertionFailedError;

/** The one place model text is neutralized before it is spliced into posted markdown. */
class MarkdownSafeTest {

  @Test
  void oneLineFlattensWhitespaceButNeutralizesNothingElse() {
    assertEquals("a b c", MarkdownSafe.oneLine("  a\n\nb\tc  "));
    // Pure flatten: backticks and angle brackets survive (the compat behaviour on-request
    // generators depend on).
    assertEquals("x ``` </details> y", MarkdownSafe.oneLine("x\n```\n</details>\ny"));
    assertEquals("", MarkdownSafe.oneLine(null));
    assertEquals("", MarkdownSafe.oneLine("   "));
  }

  @Test
  void inlineFlattensAndNeutralizesBlockBreakouts() {
    // Newline-led headings and standalone tags are flattened onto one line...
    assertFalse(MarkdownSafe.inline("Bug\n\n## Injected").contains("\n"));
    // ...and the '<' that would start an HTML tag is escaped, so no </details> can form.
    assertEquals("&lt;/details>? no", MarkdownSafe.inline("</details>? no"));
    assertFalse(MarkdownSafe.inline("a </details> b").contains("</details>"));
    assertFalse(MarkdownSafe.inline("a ``` b").contains("`"));
    assertEquals("a \\| b", MarkdownSafe.inline("a | b"));
    assertEquals("", MarkdownSafe.inline(null));
    // Benign text is returned flattened and otherwise unchanged.
    assertEquals("Close the stream", MarkdownSafe.inline("  Close the stream  "));
  }

  @Test
  void aCodeSpanHoldsANameWithItsBackticksAndLineBreaksTakenOut() {
    assertEquals("`x/@victim <img>`", MarkdownSafe.codeSpan("x/@victim\n<img>"));
    assertEquals("`a b`", MarkdownSafe.codeSpan("a` `b"));
  }

  // GitHub ends a line at a bare carriage return, which would leave the span open on its line.
  @Test
  void aCodeSpanTakesOutACarriageReturnLikeAnyOtherLineBreak() {
    assertEquals("`x <img src=x>`", MarkdownSafe.codeSpan("x\r<img src=x>"));
    assertEquals("`x <img src=x>`", MarkdownSafe.codeSpan("x\r\n<img src=x>"));
    assertEquals("<code>x &#124; y</code>", MarkdownSafe.codeSpan("x\r| y"));
  }

  // In a table row GitHub ends the cell at a pipe before it reads a span, so a name holding one is
  // a code element instead, with every punctuation character written as a character reference:
  // GitHub reads nothing in it, in a cell and in a paragraph, and it shows the name as it is.
  @Test
  void aNameHoldingAPipeIsACodeElementOfCharacterReferences() {
    assertEquals("<code>a&#124;b&#46;txt</code>", MarkdownSafe.codeSpan("a|b.txt"));
    assertEquals(
        "<code>x&#47;&#64;<span></span>victim&#124;y</code>", MarkdownSafe.codeSpan("x/@victim|y"));
    assertEquals(
        "<code>a&#124;&#60;img src&#61;x&#62; b</code>",
        MarkdownSafe.codeSpan("a|<img src=x>`\nb"));
    assertEquals("<code>a&#92;&#124;b ü</code>", MarkdownSafe.codeSpan("a\\|b ü"));
  }

  // A name is posted so that nothing in it is markup: no link, image, address, tag, mention,
  // commit or reference to an issue, with a pipe in it or without, in a paragraph and in a table
  // cell. It holds no invisible character, so a name copied from the comment is the name.
  // In a table row GitHub ends the cell at the pipe before it reads the span, so the checker reads
  // what the span held as text.
  @Test
  void aSpanHoldingAPipeIsNotInertInARow() {
    assertThrows(AssertionFailedError.class, () -> PostedNames.assertInert("x `a|@octocat` y | z"));
  }

  @Test
  void aNameIsPostedAsTextThatLinksAndReferencesNothing() {
    for (var name : PostedNames.HOSTILE) {
      var posted = MarkdownSafe.codeSpan(name);

      PostedNames.assertInert(posted);
      // In a row the name stays in its cell: it holds no pipe.
      assertEquals(name.indexOf('|') < 0, posted.startsWith("`"), posted);
      assertFalse(name.indexOf('|') >= 0 && posted.contains("|"), posted);
      assertEquals(name, PostedNames.copied(posted));
    }
  }

  // A mark that turns the direction of the text after it shows a name as another one, and a
  // control character shows as nothing or as a box: a posted name holds neither, in either form.
  @Test
  void aNameIsPostedWithoutDirectionMarksOrControlCharacters() {
    assertEquals("`gpj.exe`", MarkdownSafe.codeSpan("\u202Egpj\u202C.exe\u200E\u200F"));
    assertEquals("`ab`", MarkdownSafe.codeSpan("\u2066a\u2069\u2067b\u2068\u202A\u202B\u202D"));
    assertEquals("`a[31mb`", MarkdownSafe.codeSpan("a\u0001\u001B[31m\u007Fb\u0085"));
    assertEquals(
        "<code>a&#124;b&#91;31mc</code>",
        MarkdownSafe.codeSpan("\u202Ea|\u0001b\u001B[31m\u2066c"));
    assertEquals("<code>a&#124;b", MarkdownSafe.codeSpanStart("a\u0007|\u202Eb"));
    // What is left blank has nothing to show: blanks of any kind, or only what was taken out.
    assertEquals("(unnamed)", MarkdownSafe.codeSpan("\u00A0"));
    assertEquals("(unnamed)", MarkdownSafe.codeSpan(" \u00A0\u2003\u3000 "));
    assertEquals("(unnamed)", MarkdownSafe.codeSpan("\u202E\u0001\u2069"));
    assertEquals("`a\u00A0b`", MarkdownSafe.codeSpan("a\u00A0b"));
  }

  // A character no reader can see is not part of a posted name: a zero-width space or joiner, a
  // soft hyphen, a byte order mark, a tag character, or a combining mark with nothing to combine
  // with. A name made of those alone has nothing to show.
  @Test
  void aNameIsPostedWithoutCharactersNoReaderSees() {
    assertEquals(
        "`build`", MarkdownSafe.codeSpan("b\u200Bu\u2060i\uFEFFl\u00ADd\u200D\uDB40\uDC41"));
    assertEquals("`e\u0301 a`", MarkdownSafe.codeSpan("\u0301e\u0301 \u0301a"));
    assertEquals("<code>a&#124;b c</code>", MarkdownSafe.codeSpan("\u200Ba|\u2060b \u0301c"));
    for (var unseen :
        List.of(
            "\u200B",
            "\u2060",
            "\uFEFF",
            "\u00AD",
            "\uDB40\uDC41\uDB40\uDC7F",
            "\u0301",
            " \u0301\u200B ")) {
      assertEquals("(unnamed)", MarkdownSafe.codeSpan(unseen), unseen);
    }
    assertEquals("`a`", MarkdownSafe.codeSpanStart("\u200Ba") + "`");
    // The first tag code point is unassigned, a variation selector past the block combines, and a
    // spacing or enclosing mark alone has nothing to mark either.
    assertEquals("`ab\uDB40\uDD00`", MarkdownSafe.codeSpan("a\uDB40\uDC00b\uDB40\uDD00"));
    assertEquals("`a\u0903 b\u20DD`", MarkdownSafe.codeSpan("\u0903a\u0903 \u20DDb\u20DD"));
  }

  // A joiner some scripts need between two letters is part of the name; at an end or beside a
  // blank it joins nothing. A letter that shows as a blank does not make a name visible.
  @Test
  void aNameKeepsAJoinerBetweenLettersAndCountsBlankLettersAsBlank() {
    assertEquals("`می\u200Cخواهم.txt`", MarkdownSafe.codeSpan("می\u200Cخواهم.txt"));
    assertEquals("`a\u200Db`", MarkdownSafe.codeSpan("\u200Ca\u200Db\u200D"));
    assertEquals("`a b`", MarkdownSafe.codeSpan("a\u200C \u200Db"));
    for (var unseen :
        List.of("\u3164", "\u115F\u1160", "\u2800", "\u200C\u200D", " \u3164\u200D\u2800 ")) {
      assertEquals("(unnamed)", MarkdownSafe.codeSpan(unseen), unseen);
    }
    assertEquals("`a\u3164b`", MarkdownSafe.codeSpan("a\u3164b"));
    // Beside a blank of any kind, not only one Java's patterns call a space.
    assertEquals("`a\u00A0b`", MarkdownSafe.codeSpan("a\u00A0\u200Db"));
    assertEquals("`a\u3000b`", MarkdownSafe.codeSpan("a\u200C\u3000\u200Db"));
    assertEquals("`\u3164a`", MarkdownSafe.codeSpan("\u3164\u200Da"));
    assertEquals("`a\u200C\u200Db`", MarkdownSafe.codeSpan("a\u200C\u200Db"));
  }

  // A span with nothing in it is two backticks to GitHub, which it shows as they are.
  @Test
  void aNameWithNothingToShowIsNamedAsSuch() {
    assertEquals("(unnamed)", MarkdownSafe.codeSpan(null));
    assertEquals("(unnamed)", MarkdownSafe.codeSpan(""));
    assertEquals("(unnamed)", MarkdownSafe.codeSpan(" \n\t"));
    assertEquals("(unnamed)", MarkdownSafe.codeSpan("``"));
    assertEquals("(unnamed)", MarkdownSafe.codeSpan("` `"));
  }

  @Test
  void inlineCodeStripsBacktricksSoItCannotCloseItsSpan() {
    assertEquals("foo() bar", MarkdownSafe.inlineCode("foo()\n`bar`"));
    assertFalse(MarkdownSafe.inlineCode("a`b``c").contains("`"));
    // Inside a code span '<' and '|' are literal, so they are left intact.
    assertEquals("a</b>|c", MarkdownSafe.inlineCode("a</b>|c"));
    assertEquals("", MarkdownSafe.inlineCode(null));
  }

  @Test
  void tableCellEscapesPipesAndFoldsNewlines() {
    assertEquals("a \\| b", MarkdownSafe.tableCell("a | b"));
    assertEquals("first second", MarkdownSafe.tableCell("first\nsecond"));
    assertEquals("a\\\\b", MarkdownSafe.tableCell("a\\b"));
    assertEquals("-", MarkdownSafe.tableCell(null));
  }

  @Test
  void fenceForWidensPastTheLongestBacktickRun() {
    assertEquals("```", MarkdownSafe.fenceFor("no backticks here"));
    assertEquals("````", MarkdownSafe.fenceFor("a ``` b"));
    assertEquals("`````", MarkdownSafe.fenceFor("a ``` b ```` c"));
  }

  @Test
  void fencedBlockKeepsBenignCodeByteExactAndWidensHostileCode() {
    assertEquals("\n```\nbody\n```\n", MarkdownSafe.fencedBlock("body"));
    assertEquals("\n```\n\n```\n", MarkdownSafe.fencedBlock(null));
    var hostile = MarkdownSafe.fencedBlock("x ``` y");
    assertTrue(hostile.startsWith("\n````\n"), hostile);
    assertTrue(hostile.endsWith("````\n"), hostile);
    assertTrue(hostile.contains("x ``` y"), hostile);
  }

  @Test
  void fencedBlockCarriesAnInfoStringOnTheOpeningFence() {
    assertEquals("\n```java\ncode\n```\n", MarkdownSafe.fencedBlock("code", "java"));
    assertEquals("\n```suggestion\nnew\n```\n", MarkdownSafe.suggestionBlock("new"));
    // The suggestion fence widens with the body so a ``` inside the code cannot close it.
    var wide = MarkdownSafe.suggestionBlock("new ``` code");
    assertTrue(wide.startsWith("\n````suggestion\n"), wide);
    assertTrue(wide.endsWith("````\n"), wide);
  }

  @Test
  void inlineGuardsAMentionAndLeavesAnEmailAddressAlone() {
    assertEquals("Ask @&#8203;octocat", MarkdownSafe.inline("Ask @octocat"));
    assertEquals("@&#8203;acme/security owns it", MarkdownSafe.inline("@acme/security owns it"));
    assertEquals("Missing @&#8203;Override", MarkdownSafe.inline("Missing @Override"));
    assertEquals("@&#8203;octocat", MarkdownSafe.inline("&#64;octocat"));
    assertEquals("mail dev@example.com", MarkdownSafe.inline("mail dev@example.com"));
    // Backticks are escaped here, so a span cannot shelter the name either.
    assertEquals("&#96;@&#8203;octocat&#96;", MarkdownSafe.inline("`@octocat`"));
  }

  @Test
  void aRunOfTildesInInlineTextIsEscapedAsProseEscapesIt() {
    assertEquals("\\~\\~\\~ x", MarkdownSafe.inline("~~~ x"));
    assertEquals(MarkdownSafe.proseLine("a ~~~~ b"), MarkdownSafe.inline("a ~~~~ b"));
    assertEquals("a ~~struck~~ b ~ c", MarkdownSafe.inline("a ~~struck~~ b ~ c"));
  }
}
