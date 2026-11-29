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

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class SourceLineCodeTest {

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '~',
      value = {
        "~~|~~",
        "~   ~|~~",
        "x--|x--",
        "a #[x] #{y}|a #[x] #{y}",
        "a --b|a --b",
        "a ---b|a ---b",
        "a -|a -",
        "\"{x}\"|~  ~",
        "F\"{x}\"|~F x  ~",
        "rrrr\"{x}\"|~rrrr  ~",
        "a -- b|~a ~",
        "x = 1 --|~x = 1 ~",
        "v = 'a' + b|~v =    + b~",
        "f(\"${g(h[0])}\")|~f( g(h[0])  )~",
        "v = 'it|~v = 'it~"
      })
  void shouldKeepOnlyTheCodeOfALine(String line, String code) {
    assertEquals(code, SourceLineCode.of(line));
  }

  @Test
  void aLiteralOrCommentOpenedOnOneLineRunsToTheLineThatClosesIt() {
    assertEquals(
        List.of("def f():", "", "", " ", "return 1"),
        SourceLineCode.ofLines(
            List.of(
                "def f():",
                "    \"\"\"Summary.",
                "    Defaults to os.getenv(\"HOME\") when unset.",
                "    \"\"\"",
                "    return 1")));
    assertEquals(
        List.of("x = 1  ", "", " y = 2"),
        SourceLineCode.ofLines(List.of("x = 1 /* was", "getenv(\"X\")", "*/ y = 2")));
  }

  @Test
  void onlyALiteralsInterpolationsAreCodeOnItsInnerLines() {
    assertEquals(
        List.of("v = f", "a b ", " "),
        SourceLineCode.ofLines(List.of("v = f\"\"\"", "text {a} ${b}", "\"\"\"")));
    assertEquals(
        List.of("v = ", "b ", " "),
        SourceLineCode.ofLines(List.of("v = \"\"\"", "text {a} ${b}", "\"\"\"")));
  }

  @Test
  void linesThatEndInsideALiteralOrCommentAreEachReadOnTheirOwn() {
    // The opener may be the closer of a literal that began above the first line.
    var lines = List.of("    \"\"\"", "    return getenv(\"X\")", "x = '''a''' /* b");

    assertEquals(lines.stream().map(SourceLineCode::of).toList(), SourceLineCode.ofLines(lines));
    assertEquals("return getenv(  )", SourceLineCode.ofLines(lines).get(1));
  }

  @Test
  void aQuoteThatCannotCloseShowsTheLinesStartInsideALiteral() {
    // Text follows the second quote, so it opens a docstring and the first one closes another.
    assertEquals(
        List.of(" ", "return getenv(  )", ""),
        SourceLineCode.ofLines(
            List.of("    \"\"\"", "    return getenv(\"X\")", "    \"\"\"Next docstring.")));
  }

  @ParameterizedTest
  @ValueSource(strings = {".", "\u3002", "\uff0e", "\uff1f", "\uff01", "\u2026"})
  void aQuoteThatCannotOpenShowsTheLinesStartInsideALiteral(String end) {
    assertEquals(
        List.of("", " ", "return getenv(  )"),
        SourceLineCode.ofLines(
            List.of(
                "    Defaults to getenv(\"Y\") when",
                "    unset" + end + "\"\"\"",
                "    return getenv(\"X\")")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"?", "!"})
  void aMarkCodeIsWrittenWithBeforeAnOpeningQuoteKeepsTheCodeBeforeIt(String mark) {
    // A literal may open right after either mark, so the read on the first line stays code.
    assertEquals(
        "var a = getenv(  );",
        SourceLineCode.ofLines(
                List.of("var a = getenv(\"B\");", "String s = cond" + mark + "\"\"\""))
            .get(0));
  }

  @Test
  void aQuoteThatCannotCloseShowsTheLinesEndInsideALiteral() {
    assertEquals(
        List.of("return getenv(  )", "def next():", "", ""),
        SourceLineCode.ofLines(
            List.of(
                "return getenv(\"X\")",
                "def next():",
                "    \"\"\"A docstring the lines cut.",
                "    Defaults to getenv(\"Y\").")));
  }

  @Test
  void aCommentLeftOpenStopsTheFollowingOnlyFromItsLineOn() {
    // The opener may be a shell glob, so the lines after it are read on their own. The docstring
    // above it is still text.
    var lines =
        List.of(
            "\"\"\"Summary.",
            "Defaults to getenv(\"Y\").",
            "\"\"\"",
            "rm -rf build/*",
            "v = getenv(\"X\")");

    assertEquals(
        List.of("", "", " ", SourceLineCode.of("rm -rf build/*"), "v = getenv(  )"),
        SourceLineCode.ofLines(lines));
    // The same with bare quotes, which rule no reading out.
    assertEquals(
        List.of("", "", " ", SourceLineCode.of("rm -rf build/*"), "v = getenv(  )"),
        SourceLineCode.ofLines(
            List.of("\"\"\"", "getenv(\"Y\")", "\"\"\"", "rm -rf build/*", "v = getenv(\"X\")")));
  }

  @Test
  void quotesThatFitNeitherReadingLeaveEveryLineReadOnItsOwn() {
    var lines = List.of("text.\"\"\"", "a = getenv(\"X\")", "\"\"\"", "b = 1", "\"\"\"Word");

    assertEquals(lines.stream().map(SourceLineCode::of).toList(), SourceLineCode.ofLines(lines));
  }

  @Test
  void aKeywordWrittenRightAfterTheClosingQuoteDoesNotRuleTheReadingOut() {
    // The closer is followed by a word, but one an expression goes on with, so the literal the
    // second line opens still closes on the third and the read it names is text.
    var codes =
        SourceLineCode.ofLines(
            List.of(
                "value = (",
                "    \"\"\"docstring text",
                "    Defaults to os.getenv(\"X\").\"\"\"if cond else 0",
                ")"));

    assertEquals("value = (", codes.get(0));
    assertEquals("", codes.get(1).strip());
    assertEquals("if cond else 0", codes.get(2).strip());
    assertEquals(")", codes.get(3));
  }

  @ParameterizedTest
  @ValueSource(strings = {"instanceof String ? a : b;", "match { case s => s }", "as Any"})
  void aKeywordOfAnotherLanguageAfterTheClosingQuoteKeepsTheReadingToo(String rest) {
    var codes =
        SourceLineCode.ofLines(
            List.of("var x = \"\"\"", "    Defaults to getenv(\"X\").\"\"\"" + rest));

    assertEquals(rest, codes.get(1).strip());
  }

  @Test
  void aWordThatOnlyStartsLikeAKeywordStillRulesTheReadingOut() {
    // Read as starting outside, the last line's closer would run into "info": the lines start
    // inside a literal, and the read on the second line is code.
    assertEquals(
        List.of(" ", "v = getenv(  )", ""),
        SourceLineCode.ofLines(List.of("text\"\"\"", "v = getenv(\"X\")", "\"\"\"info on it")));
  }

  @Test
  void aQuoteThatReopensAfterAFullStopOnTheClosingLineCannotOpen() {
    // Read as starting outside, the second line closes the literal and opens another right after
    // a full stop. So the lines start inside one, and the read on the last line is code.
    assertEquals(
        List.of(" ", "  ", "return getenv(  )"),
        SourceLineCode.ofLines(
            List.of("    \"\"\"", "    \"\"\" + name.\"\"\"", "    return getenv(\"X\")")));
  }

  @Test
  void bareQuotesThatStartInOneLiteralAndEndInAnotherAreBalancedAndMisread() {
    // A known limit: nothing tells these two quotes from an opener and its closer.
    assertEquals(
        List.of("", "", " "),
        SourceLineCode.ofLines(List.of("    \"\"\"", "    return getenv(\"X\")", "    \"\"\"")));
  }
}
