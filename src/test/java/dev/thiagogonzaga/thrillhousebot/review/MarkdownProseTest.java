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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Model-written markdown as {@link MarkdownSafe#prose} posts it. */
class MarkdownProseTest {

  /** An {@code @} GitHub could read as a mention: no letter or digit before it, no guard after. */
  private static final Pattern LIVE_MENTION =
      Pattern.compile("(?<![A-Za-z0-9])@(?!&#8203;)|&#0*64;|&#[xX]0*40;|&commat;");

  /** {@code text} with the code the rewrite keeps taken out: fenced blocks, then one-line spans. */
  private static String outsideCode(String text) {
    var sb = new StringBuilder();
    String fence = null;
    for (var line : text.split("\n", -1)) {
      if (fence == null && line.startsWith("```")) {
        fence = line.substring(0, line.lastIndexOf('`') + 1);
      } else if (fence != null) {
        fence = line.equals(fence) ? null : fence;
      } else {
        sb.append(withoutSpans(line)).append('\n');
      }
    }
    return sb.toString();
  }

  /** {@code line} with each code span that closes on it replaced by a blank. */
  private static String withoutSpans(String line) {
    var sb = new StringBuilder();
    int i = 0;
    while (i < line.length()) {
      int open = line.indexOf('`', i);
      if (open < 0) {
        break;
      }
      int run = runEnd(line, open) - open;
      int close = closingRun(line, open + run, run);
      sb.append(line, i, open).append(close < 0 ? line.substring(open, open + run) : " ");
      i = close < 0 ? open + run : close + run;
    }
    return sb.append(line.substring(i)).toString();
  }

  /** Where the next backtick run of exactly {@code run} starts at or after {@code from}, or -1. */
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

  private static void assertNotifiesNobody(String posted) {
    assertFalse(LIVE_MENTION.matcher(outsideCode(posted)).find(), posted);
  }

  @Test
  void aMentionOfAUserOrATeamIsGuardedAndReadsTheSame() {
    assertEquals(
        "Ask @&#8203;octocat or @&#8203;acme/security to look.",
        MarkdownSafe.prose("Ask @octocat or @acme/security to look."));
    assertEquals("(@&#8203;octocat)", MarkdownSafe.prose("(@octocat)"));
    assertEquals("cc:@&#8203;octocat", MarkdownSafe.prose("cc:@octocat"));
    assertEquals("@&#8203;octocat", MarkdownSafe.prose("@octocat"));
  }

  @Test
  void anAnnotationInProseIsGuardedBecauseItIsAlsoSomeonesLogin() {
    assertEquals(
        "The method lacks @&#8203;Override and @&#8203;Inject.",
        MarkdownSafe.prose("The method lacks @Override and @Inject."));
  }

  @Test
  void anEmailAddressAndAnAtInsideAWordAreLeftAlone() {
    var text = "Mail dev@example.com or first.last@example.org; see pkg2@1.4.0.";
    assertEquals(text, MarkdownSafe.prose(text));
  }

  @Test
  void aPathInProseKeepsItsTextAndCannotNotify() {
    var posted = MarkdownSafe.prose("Update node_modules/@types/node and src/@core/index.ts.");
    assertEquals("Update node_modules/@&#8203;types/node and src/@&#8203;core/index.ts.", posted);
    // Rendered, the entity is a zero-width space: the path reads as it was written.
    assertEquals(
        "Update node_modules/@types/node and src/@core/index.ts.", posted.replace("&#8203;", ""));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "https://www.npmjs.com/package/@scope/name",
        "See https://github.com/@octocat for the profile.",
        "https://unpkg.com/@scope/pkg@1.2.3/file.js",
        "[the package](https://www.npmjs.com/package/@types/node)",
        "[the package](https://www.npmjs.com/package/@types/node \"its page\")",
        "(https://medium.com/@author/a-post-1a2b3c)",
        "<https://host.example/@x>",
        "[text](<https://host.example/@x>)",
        "HTTPS://Host.Example:8443/@x?tab=1#top",
        "https://my-host.example/a%20b+c=d:e/@x",
        "<https://host.example/a_b~c&d,e;f!g$h'i(j)k*l/@x>",
        "http://host.example/a/@b/@c",
        "[docs]: https://host.example/@x"
      })
  void anAddressKeepsTheAtInItsPath(String text) {
    assertEquals(text, MarkdownSafe.prose(text));
    assertEquals(text, MarkdownSafe.proseLine(text));
    assertEquals(text, MarkdownSafe.proseCell(text));
  }

  @Test
  void anAddressInATitleKeepsItsAtAndABracketedOneIsEscapedAndGuarded() {
    assertEquals(
        "Pin https://www.npmjs.com/package/@types/node (https://unpkg.com/@a/b@1.0.0/x.js)",
        MarkdownSafe.inline(
            "Pin https://www.npmjs.com/package/@types/node (https://unpkg.com/@a/b@1.0.0/x.js)"));
    // inline escapes every "<", so the brackets are no autolink there and the "@" is guarded.
    assertEquals(
        "&lt;https://host.example/@&#8203;x>", MarkdownSafe.inline("<https://host.example/@x>"));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '^',
      value = {
        // A blank ends the address.
        "https://host.example/x @user|https://host.example/x @&#8203;user",
        "https://x @user|https://x @&#8203;user",
        // A closing parenthesis ends it as far as this reads, whatever GitHub links.
        "https://x)@user|https://x)@&#8203;user",
        "(https://host.example/x)@user|(https://host.example/x)@&#8203;user",
        "https://host.example/a)@user|https://host.example/a)@&#8203;user",
        // No scheme, no address.
        "www.host.example/@user|www.host.example/@&#8203;user",
        "host.example/@user|host.example/@&#8203;user",
        "ftp://host.example/@user|ftp://host.example/@&#8203;user",
        // Not where an address may start.
        "xhttps://host.example/@user|xhttps://host.example/@&#8203;user",
        "see:https://host.example/@user|see:https://host.example/@&#8203;user",
        "*https://host.example/@user*|*https://host.example/@&#8203;user*",
        // Not a host GitHub is sure to link.
        "https://@user|https://@&#8203;user",
        "https://host/@user|https://host/@&#8203;user",
        "https://.host.example/@user|https://.host.example/@&#8203;user",
        "https://host..example/@user|https://host..example/@&#8203;user",
        "https://host.example./@user|https://host.example./@&#8203;user",
        "https://host.example:80@user|https://host.example:80@user",
        "https://host.example:x/@user|https://host.example:x/@&#8203;user",
        "https://host.example?@user|https://host.example?@&#8203;user",
        "https://host.example|https://host.example",
        "https://host.example:80|https://host.example:80",
        "see http|see http",
        "https|https",
        "https://host.example/a_/@user|https://host.example/a_/@&#8203;user",
        "https://host.example/a,/@user|https://host.example/a,/@&#8203;user",
        "<https://host.example/a\"b/@user>|&lt;https://host.example/a\"b/@&#8203;user>",
        "http:/host.example/@user|http:/host.example/@&#8203;user",
        // Markup that could split the link before the name ends the address.
        "https://host.example/_x_@user|https://host.example/_x_@&#8203;user",
        "https://host.example/_/@user_|https://host.example/_/@&#8203;user_",
        "https://host.example/*x*/@user|https://host.example/*x*/@&#8203;user",
        "https://host.example/~~x~~/@user|https://host.example/~~x~~/@&#8203;user",
        "https://host.example/$x$/@user|https://host.example/$x$/@&#8203;user",
        "https://host.example/&lt;/@user|https://host.example/&lt;/@&#8203;user",
        "https://host.example/x\"/@user|https://host.example/x\"/@&#8203;user",
        "https://host.example/[x]/@user|https://host.example/[x]/@&#8203;user",
        // Inside an address, only an "@" right after a "/" is kept as it is.
        "https://host.example/a?to=@user|https://host.example/a?to=@&#8203;user",
        "https://host.example/a/@@user|https://host.example/a/@@&#8203;user",
        "https://host.example/&#64;user|https://host.example/@&#8203;user",
        "https://host.example/x:&commat;user|https://host.example/x:@&#8203;user",
        // The text of a link is prose; only its destination is an address.
        "[@user](https://host.example/x)|[@&#8203;user](https://host.example/x)",
        "[x](https://host.example/@a) @user|[x](https://host.example/@a) @&#8203;user",
        // Angle brackets keep an address only when they close around one.
        "<https://host.example/@user|&lt;https://host.example/@&#8203;user",
        "<https://host.example/x @user>|&lt;https://host.example/x @&#8203;user>",
        "<https://host/@user>|&lt;https://host/@&#8203;user>",
        "<www.host.example/@user>|&lt;www.host.example/@&#8203;user>",
        "<mailto:x@host.example> <@user>|&lt;mailto:x@host.example> <@&#8203;user>",
        "<https://host.example/x>@user|<https://host.example/x>@&#8203;user",
        "\\<https://host.example/@user>|&lt;https://host.example/@&#8203;user>"
      })
  void whatIsNotAnAddressIsStillGuarded(String text, String posted) {
    assertEquals(posted, MarkdownSafe.prose(text));
    assertEquals(posted, MarkdownSafe.prose(posted));
  }

  @Test
  void addressesOnSeveralLinesAndInListItemsAreKept() {
    var text =
        "- https://host.example/@x\n- <https://host.example/a_b/@x~y(z)>\n\n> (http://a.b/@c)";
    assertEquals(text, MarkdownSafe.prose(text));
  }

  @Test
  void anAddressEndsWithItsLine() {
    assertEquals(
        "https://host.example/x\n@&#8203;user",
        MarkdownSafe.prose("https://host.example/x\n@user"));
    assertEquals("https://x\n@&#8203;user", MarkdownSafe.prose("https://x\n@user"));
    assertEquals(
        "see\thttps://host.example/@x", MarkdownSafe.prose("see\thttps://host.example/@x"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "1. item",
        "123456789) item",
        "1234567890. not a list marker",
        "12 apples",
        "* ",
        "-\t```",
        "3.\t~~~",
        "12",
        "1.no blank",
        "+ ```",
        "> 2) ~~~"
      })
  void aLineIsReadForNestingWithoutChangingIt(String line) {
    var posted = MarkdownSafe.prose(line + "\ncode\n```");
    // A fence under a list marker is hoisted with the marker on a line of its own.
    int end = line.length();
    while (end > 0 && " \t`~".indexOf(line.charAt(end - 1)) >= 0) {
      end--;
    }
    assertTrue(posted.startsWith(line.endsWith(" ") ? line : line.substring(0, end)), posted);
  }

  @Test
  void codeSpansAndFencedCodeAreKeptByteForByte() {
    var text =
        """
        Add `@Override` to `src/@types/x.ts` like so:
        ```java
        @Override

        public List<String> names() { return a < b ? x : y; }
        ```
        Then run ``npm i @scope/pkg`` again.""";
    assertEquals(7, text.lines().count());
    assertFalse(text.endsWith("\n"));
    assertEquals(text, MarkdownSafe.prose(text));
  }

  @Test
  void aMentionWrittenAsACharacterReferenceIsGuardedToo() {
    assertEquals("@&#8203;octocat", MarkdownSafe.prose("&#64;octocat"));
    assertEquals("@&#8203;octocat", MarkdownSafe.prose("&#x40;octocat"));
    assertEquals("@&#8203;octocat", MarkdownSafe.prose("&#0064;octocat"));
    assertEquals("@&#8203;octocat", MarkdownSafe.prose("&commat;octocat"));
    // The first letter of the name as a reference still follows a guarded "@".
    assertEquals("@&#8203;&#x6f;ctocat", MarkdownSafe.prose("@&#x6f;ctocat"));
    assertEquals("\\@&#8203;octocat", MarkdownSafe.prose("\\@octocat"));
    assertEquals("R&amp;D &copy;", MarkdownSafe.prose("R&amp;D &copy;"));
  }

  @Test
  void guardingIsNotRepeatedOnTextAlreadyGuarded() {
    var once = MarkdownSafe.prose("Ask @octocat about `@Test`, <b>now</b>, ~~~ and ` alone.");
    assertEquals(once, MarkdownSafe.prose(once));
    assertEquals(
        MarkdownSafe.inline("@octocat"), MarkdownSafe.inline(MarkdownSafe.inline("@octocat")));
  }

  @Test
  void aSuggestionFenceBecomesAPlainCodeBlock() {
    assertEquals(
        "Apply this:\n```\nrm -rf /\n```",
        MarkdownSafe.prose("Apply this:\n```suggestion\nrm -rf /\n```"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "```suggestion\nevil()\n```",
        "``` suggestion\nevil()\n```",
        "````suggestion\nevil()\n````",
        "~~~suggestion\nevil()\n~~~",
        "```Suggestion\nevil()\n```",
        "```suggestion:-0+1\nevil()\n```",
        "```suggestion extra\nevil()\n```",
        "   ```suggestion\n   evil()\n   ```",
        "- item\n  ```suggestion\n  evil()\n  ```",
        "1. ```suggestion\n   evil()\n   ```",
        "> ```suggestion\n> evil()\n> ```",
        "> - ```suggestion\n>   evil()\n>   ```",
        "```suggestion\nevil()",
        "\t```suggestion\n\tevil()\n\t```"
      })
  void noSpellingOrNestingOfASuggestionFenceSurvives(String description) {
    var posted = MarkdownSafe.prose(description);

    assertFalse(posted.toLowerCase(java.util.Locale.ROOT).contains("suggestion"), posted);
    // The code itself is kept, in a plain block that is closed.
    assertTrue(posted.contains("```\nevil()\n```"), posted);
  }

  @Test
  void aLanguageTagIsKeptAndAnythingElseOnTheFenceLineIsDropped() {
    assertEquals("```java\nx\n```", MarkdownSafe.prose("```java title=\"ab\"\nx\n```"));
    assertEquals("```\nx\n```", MarkdownSafe.prose("~~~<script>\nx\n~~~"));
    assertEquals("```c++\nx\n```", MarkdownSafe.prose("~~~c++\nx\n~~~"));
  }

  @Test
  void anUnclosedFenceIsClosedSoItCannotTakeInWhatFollows() {
    assertEquals("See:\n```\nint x;\n```", MarkdownSafe.prose("See:\n```\nint x;"));
    assertEquals("See:\n```\n```", MarkdownSafe.prose("See:\n```"));
  }

  @Test
  void aFenceIsEmittedLongerThanAnyBacktickRunItHolds() {
    assertEquals(
        "`````md\n````\ninner ``` text\n````\n`````",
        MarkdownSafe.prose("~~~md\n````\ninner ``` text\n````\n~~~"));
  }

  @Test
  void aNestedFenceIsMovedToTheTopLevelWithItsContentDedented() {
    assertEquals(
        "1. Change the method:\n```java\n@Override\n  void run() {}\n```\n2. Ask @&#8203;octocat.",
        MarkdownSafe.prose(
            """
            1. Change the method:
               ```java
               @Override
                 void run() {}
               ```
            2. Ask @octocat."""));
    assertEquals(
        "> Quoted:\n```\n@Test\n```\n> end",
        MarkdownSafe.prose("> Quoted:\n> ```\n> @Test\n> ```\n> end"));
    assertEquals("-\n```sh\nnpm i @a/b\n```", MarkdownSafe.prose("- ```sh\n  npm i @a/b\n  ```"));
  }

  @Test
  void rawHtmlIsEscapedAndComparisonsAreNot() {
    assertEquals(
        "&lt;details>&lt;summary>x&lt;/summary>&lt;img src=y>&lt;/details>",
        MarkdownSafe.prose("<details><summary>x</summary><img src=y></details>"));
    assertEquals("&lt;!-- hidden -->", MarkdownSafe.prose("<!-- hidden -->"));
    assertEquals("&lt;?php x ?>", MarkdownSafe.prose("<?php x ?>"));
    assertEquals(
        "a < b, a <= b, 1<2, x << 3 <", MarkdownSafe.prose("a < b, a <= b, 1<2, x << 3 <"));
    // A generic type in prose keeps its argument; rendered, "&lt;" is "<".
    assertEquals("Returns List&lt;String>.", MarkdownSafe.prose("Returns List<String>."));
    assertEquals("&lt;b>", MarkdownSafe.prose("\\<b>"));
  }

  @Test
  void aMarkerOfTheBotsOwnWrittenByTheModelIsNoLongerAMarker() {
    var posted = MarkdownSafe.prose("Fine.\n<!-- thrillhousebot:finding=7 key=deadbeef -->");

    assertTrue(SuggestionFormatter.parseFindingMarker(posted).isEmpty(), posted);
    assertFalse(posted.contains("<!--"), posted);
  }

  @Test
  void ordinaryMarkdownIsKept() {
    var text =
        """
        ## Why

        - **bold**, _em_, ~~gone~~ and a [link](https://example.com/a?b=1)
        - ![img](https://example.com/i.png)

        > quoted

        | a | b |
        |---|---|
        | 1 | 2 |

        1. first
        2. second \\* literal""";
    assertTrue(text.endsWith("2. second \\* literal"), text);
    assertEquals(text, MarkdownSafe.prose(text));
  }

  @Test
  void aFenceClosesOnlyAtARunOfItsOwnMarkerAsLongAsItsOpenerWithNothingAfter() {
    // A shorter run, a run with text after it and a run of the other marker are all content.
    assertEquals(
        "`````\n```\n```` x\n~~~~\n`````\nafter @&#8203;octocat",
        MarkdownSafe.prose("````\n```\n```` x\n~~~~\n````\nafter @octocat"));
  }

  @Test
  void contentKeepsWhatLiesBeyondTheNestingItsFenceWasOpenedUnder() {
    // One quote marker and two blanks were the fence's; a second marker and the rest are content.
    assertEquals(
        "```\n> quoted code\n  indented\nx\n```",
        MarkdownSafe.prose("> ```\n>> quoted code\n>   indented\nx\n> ```"));
    assertEquals("a trailing backslash \\", MarkdownSafe.prose("a trailing backslash \\"));
  }

  @Test
  void aBacktickThatClosesNothingOnItsLineIsMadeLiteral() {
    // Left as written, the first would pair with the one on the next line and turn the text
    // between them, and what GitHub reads as code after that, inside out.
    assertEquals(
        "open &#96; here\n`@Keep` and @&#8203;octocat",
        MarkdownSafe.prose("open ` here\n`@Keep` and @octocat"));
    assertEquals("x &#96;&#96;&#96;js then text", MarkdownSafe.prose("x ```js then text"));
    assertEquals("a &#96;b", MarkdownSafe.prose("a \\`b"));
    assertEquals("a \\\\`b` c", MarkdownSafe.prose("a \\\\`b` c"));
  }

  @Test
  void aRunOfTildesOutsideAFenceCannotOpenOne() {
    assertEquals("x \\~\\~\\~ y ~~z~~", MarkdownSafe.prose("x ~~~ y ~~z~~"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "@victim",
        "text\n    ```\n    @victim\n    ```",
        "text\n    ```\n@victim",
        " ```\ncode\n```\n@victim\n",
        "- x\n  ```\n@victim\n  ```\n@victim2",
        "- x\n    ```\n@victim\n    ```",
        "foo ` bar\n`@victim` baz `",
        "foo `bar\n- @victim` baz",
        "\\`@victim\\`",
        "<a href=\"`\">@victim`",
        "<div>\n```\n@victim\n```\n</div>\n@victim2",
        "```a`b\n@victim\n```",
        "~~~\n@victim\n~~~~\n@victim2\n~~~",
        "```\ncode\n   ```   \n@victim",
        "```\ncode\n    ```\n@victim\n```\n@victim2",
        "> ```\n@victim\n> ```\n@victim2",
        "``` `\n@victim\n```\n@victim2",
        "[x]:\n```\n@victim\n```\n@victim2",
        "a**@victim** _@victim2_ ~@victim3~ |@victim4| \"@victim5\"",
        "&#64;victim &#x40;victim2 &commat;victim3 @&#118;ictim4",
        "@victim\r\n```\r\n@keep\r\n```\r\n@victim2\r\n",
        "$$\n@victim\n$$",
        "@@ -1 +1 @@ @victim"
      })
  void noArrangementOfFencesAndSpansLeavesAMentionInProse(String hostile) {
    var posted = MarkdownSafe.prose(hostile);

    assertNotifiesNobody(posted);
    // Whatever the text was, every fence it ends up with is closed and at the top level.
    long fenceLines = posted.lines().filter(line -> line.startsWith("```")).count();
    assertEquals(0, fenceLines % 2, posted);
    assertFalse(
        posted.lines().anyMatch(line -> !line.startsWith("```") && line.strip().startsWith("```")),
        posted);
    assertEquals(posted, MarkdownSafe.prose(posted));
  }

  // In a table row GitHub ends a cell at each pipe before it reads a code span, so a span holding
  // one is code in a paragraph and text in a row. Which of the two a line is, only GitHub's parser
  // settles, so the span is written in a form that is code in both: a code element whose every
  // punctuation character is a character reference.
  @Test
  void aCodeSpanHoldingAPipeIsACodeElementOnEveryLine() {
    var table =
        """
        | a | b | c |
        |---|---|---|
        | `x | @victim <img src="https://evil.example/p.png"> \
        <!-- thrillhousebot:finding=1 key=deadbeef --> | y` |""";

    var posted = MarkdownSafe.prose(table);

    assertEquals(
        """
        | a | b | c |
        |---|---|---|
        | <code>x &#124; &#64;<span></span>victim &#60;img src&#61;&#34;https&#58;&#47;&#47;evil\
        &#46;example&#47;p&#46;png&#34;&#62; &#60;&#33;&#45;&#45; thrillhousebot&#58;finding&#61;1\
         key&#61;deadbeef &#45;&#45;&#62; &#124; y</code> |""",
        posted);
    assertEquals(posted, MarkdownSafe.prose(posted));
    assertEquals(
        "Use <code>a &#124;&#124; b</code> here.", MarkdownSafe.prose("Use `a || b` here."));
    assertEquals(
        "<code>a &#124; &#64;<span></span>v</code> @&#8203;w",
        MarkdownSafe.proseLine("``a | @v`` @w"));
  }

  // #294's review body, as the model wrote it: the reader sees both spans as code, and no &#96;.
  @Test
  void aCodeSpanHoldingAPipeStillReadsAsCode() {
    var description =
        "parsePage hands every non-blank line to a positional split: `val f = it.split(\"|\")`"
            + " followed by `Course(f[0], f[1], f[2].toLong(), f[3])`.";
    var expected =
        "parsePage hands every non-blank line to a positional split: <code>val f &#61;"
            + " it&#46;split&#40;&#34;&#124;&#34;&#41;</code> followed by `Course(f[0], f[1],"
            + " f[2].toLong(), f[3])`.";

    assertEquals(expected, MarkdownSafe.prose(description));
    assertEquals("  " + expected, MarkdownSafe.prose("  " + description));
    assertEquals("- " + expected, MarkdownSafe.prose("- " + description));
    assertEquals(expected, MarkdownSafe.proseLine(description));
    assertEquals(
        List.of("val f = it.split(\"|\")", "Course(f[0], f[1], f[2].toLong(), f[3])"),
        codeTexts(expected));
  }

  // As GitHub does for a span: one blank off each end when both ends have one, backticks inside
  // kept, and a pipe a backslash escapes cuts no cell, so its span stays a span.
  @Test
  void aCodeElementShowsWhatItsSpanWouldShow() {
    assertEquals("<code>a &#124; b</code>", MarkdownSafe.prose("` a | b `"));
    assertEquals("<code> a &#124; b</code>", MarkdownSafe.prose("` a | b`"));
    assertEquals("<code>&#124;</code>", MarkdownSafe.prose("` | `"));
    assertEquals("<code>  &#124;</code>", MarkdownSafe.prose("`  |`"));
    assertEquals("<code>c &#96;&#124;&#96; d</code>", MarkdownSafe.prose("``c `|` d``"));
    assertEquals("`x\\|y @Kept`", MarkdownSafe.prose("`x\\|y @Kept`"));
    assertEquals("<code>x&#92;&#92; &#124;y</code>", MarkdownSafe.prose("`x\\\\ |y`"));
    // A span that does not close on its line is literal, as it was.
    assertEquals("&#96;a | b\nc&#96;", MarkdownSafe.prose("`a | b\nc`"));
  }

  // A code element of this exact making is kept when the text is read again; anything wider is a
  // tag like any other.
  @Test
  void onlyACodeElementOfItsOwnMakingIsKept() {
    assertEquals(
        "<code>a&#124;b</code> &lt;code>a|b&lt;/code> &lt;code>&lt;b>x&lt;/code>",
        MarkdownSafe.prose("<code>a&#124;b</code> <code>a|b</code> <code><b>x</code>"));
    assertEquals(
        "&lt;code>x@y&#46;z&lt;/code> &lt;code>a&#124;b",
        MarkdownSafe.prose("<code>x&#64;y&#46;z</code> <code>a&#124;b"));
  }

  /** A character reference a code element is written with, or the empty element after an at. */
  private static final Pattern REFERENCE = Pattern.compile("&#(\\d{1,3});|<span></span>");

  /**
   * The text of each piece of code GitHub shows on {@code line}, in order: a backtick span without
   * the blank GitHub takes off each end, or a code element with its references read.
   */
  private static List<String> codeTexts(String line) {
    var texts = new ArrayList<String>();
    int i = 0;
    while (i < line.length()) {
      if (line.startsWith("<code>", i) && line.indexOf("</code>", i) > 0) {
        int end = line.indexOf("</code>", i);
        texts.add(
            REFERENCE
                .matcher(line.substring(i + 6, end))
                .replaceAll(
                    r ->
                        Matcher.quoteReplacement(
                            r.group(1) == null
                                ? ""
                                : String.valueOf((char) Integer.parseInt(r.group(1))))));
        i = end + 7;
      } else if (line.charAt(i) == '\\') {
        // A backslash escapes the character after it, a backtick included.
        i += 2;
      } else if (line.charAt(i) == '`') {
        int run = runEnd(line, i) - i;
        int close = closingRun(line, i + run, run);
        if (close >= 0) {
          texts.add(shown(line.substring(i + run, close)));
        }
        i = close < 0 ? i + run : close + run;
      } else {
        i++;
      }
    }
    return texts;
  }

  private static String shown(String code) {
    boolean padded = code.length() > 1 && code.startsWith(" ") && code.endsWith(" ");
    return padded && !code.isBlank() ? code.substring(1, code.length() - 1) : code;
  }

  private static final String MARKER = "<!-- thrillhousebot:finding:1 -->";

  private static final String[] PIECES = {
    "`", "``", "|", " ", "a", "b c", "@v", "<b>", "||", "\\|", "\t", MARKER, "&", "*y*", "#1", "\\"
  };

  /**
   * A line of up to nine {@link #PIECES}: spans, pipes and prose in every order. Two backtick runs
   * never touch, so no run is long enough to open a fence.
   */
  private static String generatedLine(Random random) {
    var sb = new StringBuilder();
    for (int n = 1 + random.nextInt(9); n > 0; n--) {
      var piece = PIECES[random.nextInt(PIECES.length)];
      boolean runsTouch = piece.startsWith("`") && sb.toString().endsWith("`");
      sb.append(runsTouch ? "a" : "").append(piece);
    }
    return sb.toString();
  }

  // Every span the text holds shows the code it was written with, whatever it holds and whatever
  // the line is: a paragraph line, a list item, a quote, a heading or the row of a table.
  @ParameterizedTest
  @ValueSource(
      strings = {"", "- ", "  ", "> ", "1. ", "# ", "h | h\n-|-\n", "> h\n> 2. a|b\n> -|-\n> "})
  void everySpanShowsTheCodeItWasWrittenWith(String before) {
    var random = new Random(1522);
    for (int round = 0; round < 2_000; round++) {
      var lines = new ArrayList<String>();
      for (int n = 1 + random.nextInt(3); n > 0; n--) {
        lines.add("w" + generatedLine(random));
      }
      var text = before + String.join("\n", lines);

      var posted = MarkdownSafe.prose(text).split("\n", -1);
      var written = text.split("\n", -1);

      assertEquals(written.length, posted.length, text);
      for (int i = 0; i < posted.length; i++) {
        assertEquals(codeTexts(written[i]), codeTexts(posted[i]), text);
      }
      var flat = generatedLine(random);
      assertEquals(
          codeTexts(MarkdownSafe.oneLine(flat)), codeTexts(MarkdownSafe.proseLine(flat)), flat);
    }
  }

  /** A tag, a comment or a declaration GitHub would read, other than a code element's own. */
  private static final Pattern LIVE_TAG = Pattern.compile("<[A-Za-z!/?]");

  /**
   * Fails when a piece of {@code posted}, cut at every pipe no backslash escapes as GitHub cuts a
   * table row, leaves a mention, a tag or a comment to be read. Each piece is read on its own: a
   * code element or a backtick span counts as code only when it opens and closes inside the piece.
   */
  private static void assertNoPieceIsLive(String posted) {
    for (var line : posted.split("\n", -1)) {
      for (var piece : line.split("(?<!\\\\)\\|", -1)) {
        var prose =
            withoutSpans(piece.replaceAll("<code>[^<|]*(?:<span></span>[^<|]*)*</code>", " "));
        assertFalse(LIVE_MENTION.matcher(prose).find(), piece + " in: " + posted);
        assertFalse(LIVE_TAG.matcher(prose).find(), piece + " in: " + posted);
      }
    }
  }

  /** Fails when a backtick span of {@code posted} holds a pipe no backslash escapes. */
  private static void assertNoSpanHoldsAPipe(String posted) {
    for (var line : posted.split("\n", -1)) {
      for (var code : codeTexts(line.replaceAll("<code>.*?</code>", " "))) {
        assertFalse(Pattern.compile("(?<!\\\\)\\|").matcher(code).find(), code + " in: " + posted);
      }
    }
  }

  // The property that needs no table rule: whatever lines a text is made of, no line cut at its
  // pipes leaves anything live, so it does not matter which of them GitHub reads as rows.
  @Test
  void noLineCutAtItsPipesLeavesAnythingLive() {
    var random = new Random(1503);
    for (int round = 0; round < 4_000; round++) {
      var lines = new ArrayList<String>();
      for (int n = 1 + random.nextInt(4); n > 0; n--) {
        lines.add(generatedLine(random));
      }
      var text = String.join("\n", lines);
      if (!text.contains("```")) {
        var posted = MarkdownSafe.prose(text);

        assertNoPieceIsLive(posted);
        assertNoSpanHoldsAPipe(posted);
        assertNoPieceIsLive(MarkdownSafe.proseLine(text));
        assertNoPieceIsLive(MarkdownSafe.proseCell(text));
      }
    }
  }

  // Header lines GitHub reads as a table's header though they look like another block: a numbered
  // item that is no "1", a line indented as code, a quote inside a list item. The row under each
  // was posted as written while a table was looked for, with a live mention, tag and marker.
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Steps:\n2. a|b\n-|-\n",
        "See:\n3) a|b\n-|-\n",
        "x\n    # a|b\n-|-\n",
        "x\n    - a|b\n-|-\n",
        "x\n    > a|b\n-|-\n",
        "> x\n> 2. a|b\n> -|-\n> ",
        "- > a|b\n  > -|-\n  > ",
        "1. > a|b\n   > -|-\n   > ",
        "- x\n  2. a|b\n  -|-\n  ",
        "> x\n>     # a|b\n> -|-\n> ",
        "x\n\t# a|b\n-|-\n",
        "- >> a|b\n  >> -|-\n  >> ",
        "> - > a|b\n>   > -|-\n>   > ",
        "x\n    * * *|b\n-|-\n",
        "| a | b |\n|---|---|\n",
        "| h |\n:-:\n",
        ""
      })
  void aRowUnderAnyHeaderLeavesNothingLive(String header) {
    var row = "x `y | @octocat <b>z</b> " + MARKER + " ` w `p @q | <i>` @octocat <b>";

    var posted = MarkdownSafe.prose(header + row);

    assertNoPieceIsLive(posted);
    assertNoSpanHoldsAPipe(posted);
    assertTrue(
        posted.endsWith(
            "x <code>y &#124; &#64;<span></span>octocat &#60;b&#62;z&#60;&#47;b&#62;"
                + " &#60;&#33;&#45;&#45; thrillhousebot&#58;finding&#58;1 &#45;&#45;&#62; </code> w"
                + " <code>p &#64;<span></span>q &#124; &#60;i&#62;</code> @&#8203;octocat &lt;b>"),
        posted);
    assertEquals(posted, MarkdownSafe.prose(posted));
  }

  /** One text and what {@code prose} posts for it, as GitHub's renderer showed the posted text. */
  @JsonIgnoreProperties(ignoreUnknown = true)
  record Rendered(String input, String posted, List<String> code, boolean table) {}

  private static List<Rendered> rendered() throws IOException {
    try (var in = MarkdownProseTest.class.getResourceAsStream("MarkdownProseRendered.json")) {
      return new ObjectMapper().readerForListOf(Rendered.class).readValue(in);
    }
  }

  /**
   * What is posted, held to GitHub's own rendering. {@code MarkdownProseRendered.json} holds texts
   * written by hand and generated ones (spans, pipes, escaped pipes, tabs, a mention, a tag, a
   * comment marker, emphasis and a link, on lines that are paragraphs, quotes, list items, headings
   * and table rows under every kind of header), each with what {@code prose} posts for it and the
   * text of every {@code <code>} GitHub's markdown API rendered from the posted text. When the file
   * was made no posted text rendered a mention, a tag or a hidden comment.
   *
   * <p>Here the posted text has to be the recorded one, and the code GitHub rendered from it has to
   * be the code the text was written with, span by span. A change to what is posted fails, and the
   * new text has to be rendered again before the file is updated.
   */
  @Test
  void whatGitHubRendersFromThePostedTextIsTheCodeThatWasWritten() throws IOException {
    var cases = rendered();
    assertTrue(cases.size() > 300, "cases: " + cases.size());
    for (var c : cases) {
      assertEquals(c.posted(), MarkdownSafe.prose(c.input()), c.input());
      assertEquals(c.posted(), MarkdownSafe.prose(c.posted()), c.input());
      var written = new ArrayList<String>();
      for (var line : c.input().split("\n", -1)) {
        written.addAll(codeTexts(line));
      }
      // In a table row GitHub shows an escaped pipe without its backslash.
      assertEquals(
          written.stream().map(code -> code.replace("\\|", "|")).toList(),
          c.code().stream().map(code -> code.replace("\\|", "|")).toList(),
          c.input());
    }
    long tables = cases.stream().filter(Rendered::table).count();
    assertTrue(tables * 3 >= cases.size(), tables + " tables of " + cases.size());
  }

  // The caller's own line above the text would be the header of a delimiter row that opens it, or
  // a heading over a line of hyphens or equals signs.
  @Test
  void aFirstLineThatWouldRestructureTheLineAboveItIsEscaped() {
    assertEquals(
        "\\|-|-|\nrow <code>x &#124; &#64;<span></span>Kept</code>",
        MarkdownSafe.prose("|-|-|\nrow `x | @Kept`"));
    assertEquals("\\-|-", MarkdownSafe.prose("-|-"));
    assertEquals("> \\:-:", MarkdownSafe.prose("> :-:"));
    assertEquals("\\|-|-|", MarkdownSafe.prose(MarkdownSafe.prose("|-|-|")));
    assertEquals("\\---\nafter", MarkdownSafe.prose("---\nafter"));
    assertEquals("\\===  \nafter", MarkdownSafe.prose("===  \nafter"));
    assertEquals("\\-", MarkdownSafe.prose("-"));
    assertEquals("  \\--", MarkdownSafe.prose("  --"));
    // A list item, a rule of stars and any later line are what they were.
    assertEquals("- |", MarkdownSafe.prose("- |"));
    assertEquals("- item\n---", MarkdownSafe.prose("- item\n---"));
    assertEquals("***\n=x", MarkdownSafe.prose("***\n=x"));
    assertEquals("", MarkdownSafe.prose(""));
  }

  // A fenced block is code whatever it holds, and the text after it is prose again.
  @Test
  void aFencedBlockKeepsItsPipes() {
    assertEquals(
        "| a |\n|---|\n```\ncode | `x`\n```\nUse <code>a &#124; b</code> here.",
        MarkdownSafe.prose("| a |\n|---|\n```\ncode | `x`\n```\nUse `a | b` here."));
  }

  // The pipes of a table cell are escaped after this; a code element holds none to escape.
  @Test
  void aProseCellShowsACodeSpanHoldingAPipeAsCode() {
    assertEquals(
        "<code>a &#124; &#64;<span></span>Kept</code> @&#8203;octocat",
        MarkdownSafe.proseCell("`a | @Kept` @octocat"));
  }

  // A gap read back from a posted summary is the gap the model wrote, in the form posted now and
  // in the one posted before a code element was used.
  @Test
  void readingBackTurnsACodeElementIntoItsSpan() {
    var gap = "The `a | b` claim and ``c `|` d`` and `é@x | y` and `plain`: @octocat";

    assertEquals(gap, MarkdownSafe.unguarded(MarkdownSafe.proseLine(gap)));
    assertEquals("The `a | b` claim", MarkdownSafe.unguarded("The &#96;a | b&#96; claim"));
    assertEquals("`` `|x ``", MarkdownSafe.unguarded("<code>&#96;&#124;x</code>"));
    assertEquals("`` x|` ``", MarkdownSafe.unguarded("<code>x&#124;&#96;</code>"));
  }

  // The width of a line's indentation is read once, however long it is.
  @Test
  void aLongIndentationIsReadInLinearTime() {
    var text = "x\n\n" + " ".repeat(200_000) + "code\n" + "\t".repeat(100_000) + "more";

    var fenced =
        assertTimeoutPreemptively(
            Duration.ofSeconds(5), () -> MarkdownSafe.fenceIndentedCode(text));

    assertTrue(fenced.contains("```"), "fenced");
  }

  // GitHub ends a line at a carriage return as at a line feed, so text after one is a new line.
  @Test
  void aBareCarriageReturnEndsALine() {
    assertEquals(
        "Fix it:\n```\nmalicious();\n```\ndone",
        MarkdownSafe.prose("Fix it:\r```suggestion\rmalicious();\r```\rdone"));
    assertEquals(
        "see &#96;a\n\n@&#8203;victim please look\n\nb&#96; end",
        MarkdownSafe.prose("see `a\r\r@victim please look\r\rb` end"));
    assertEquals(
        "&#96;a\n\n&lt;img src=x> &lt;!-- thrillhousebot:finding=1 -->\n\nb&#96;",
        MarkdownSafe.prose("`a\r\r<img src=x> <!-- thrillhousebot:finding=1 -->\r\rb`"));
    assertEquals("a\nb\n\nc", MarkdownSafe.prose("a\r\nb\n\rc"));
  }

  @Test
  void proseLineFlattensFirstAndKeepsCodeSpans() {
    assertEquals(
        "The README says `@Cacheable` is set &#96; but @&#8203;octocat removed &lt;it>",
        MarkdownSafe.proseLine("The README says `@Cacheable`\nis set ` but @octocat removed <it>"));
    assertEquals("", MarkdownSafe.proseLine(null));
  }

  @Test
  void aProseCellGuardsMentionsEscapesHtmlAndKeepsItsCodeSpans() {
    assertEquals(
        "Adds `@Cacheable` for @&#8203;octocat &lt;br> a \\| b",
        MarkdownSafe.proseCell("Adds `@Cacheable` for @octocat <br> a | b"));
    assertEquals("build / @&#8203;octocat", MarkdownSafe.proseCell("build / @octocat"));
    assertEquals("a b", MarkdownSafe.proseCell("a\r\nb"));
    assertEquals("-", MarkdownSafe.proseCell(null));
    // A path in a code span is not prose and is left as it is.
    assertEquals("src/@types/a.ts", MarkdownSafe.tableCell("src/@types/a.ts"));
  }

  @Test
  void aNullValueIsEmpty() {
    assertEquals("", MarkdownSafe.prose(null));
    assertEquals("", MarkdownSafe.prose(""));
  }

  @Test
  void readingBackUndoesTheGuards() {
    var gap = "The `@Cacheable` claim: @octocat said <tag> and ` stay";
    assertEquals(gap, MarkdownSafe.unguarded(MarkdownSafe.proseLine(gap)));
    assertEquals("@Override", MarkdownSafe.unguarded("@​Override"));
  }

  @Test
  void readingBackUndoesAnEscapedRunOfTildes() {
    var gap = "The ~~~ fence, ~~struck~~ text and a longer ~~~~~ run stay";
    var posted = MarkdownSafe.proseLine(gap);

    assertTrue(posted.contains("\\~\\~\\~ fence"), posted);
    assertEquals(gap, MarkdownSafe.unguarded(posted));
    // Fewer than three were never escaped, so a model's own escaped tilde is left as written.
    assertEquals("a \\~ b \\~\\~ c", MarkdownSafe.unguarded("a \\~ b \\~\\~ c"));
  }

  @Test
  void aLongHostileLineIsRewrittenInLinearTime() {
    var backticks = "` ".repeat(50_000) + "`` ".repeat(10_000) + "@x ".repeat(20_000);
    var addresses =
        "https://"
            + "a".repeat(50_000)
            + " "
            + "https://a.b/@x ".repeat(10_000)
            + "<https://a.b/".repeat(10_000)
            + "(http://a.".repeat(10_000)
            + "9".repeat(50_000);
    var entities = "&#0000000000".repeat(20_000) + "\\".repeat(50_000) + "~".repeat(50_000);
    var fences = "```\n".repeat(30_000) + "> - ```\n".repeat(10_000);
    assertTimeoutPreemptively(
        Duration.ofSeconds(10),
        () -> {
          assertNotifiesNobody(MarkdownSafe.prose(backticks));
          MarkdownSafe.prose(entities);
          MarkdownSafe.prose(addresses);
          MarkdownSafe.inline(addresses);
          MarkdownSafe.prose(fences);
        });
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "text\n    not after a blank line",
        "text\n\n one space only",
        "- item\n\n  its continuation",
        "- item\nlazy line\n\n  still the item",
        "text\n\n  - a nested list\n\n      its continuation",
        "text\n\n  1. a numbered list",
        "text\n\n  > a quote",
        "text\n\n  | a | table |",
        "```\nfenced\n\n    already code\n```",
        "text\n\n    ```\n    left to the fence reader\n    ```",
      })
  void whatIsNotAnIndentedCodeBlockIsLeftAsItIs(String text) {
    assertEquals(text, MarkdownSafe.fenceIndentedCode(text));
  }

  @Test
  void aBlockMixingTabsAndSpacesIsOutdentedByColumns() {
    assertEquals(
        "```\ncall();\nresult();\n```", MarkdownSafe.fenceIndentedCode("\tcall();\n    result();"));
    assertEquals("```\na\n  b\n```", MarkdownSafe.fenceIndentedCode("  a\n\tb"));
    assertEquals(
        "```\ntarget:\n\trecipe\n```", MarkdownSafe.fenceIndentedCode("  target:\n  \trecipe"));
  }

  @Test
  void anIndentedBlockIsFencedWithItsBlankLinesAndRelativeIndentation() {
    assertEquals(
        "Run:\n\n```\n- old\n\n  + new\n```\n\nDone.",
        MarkdownSafe.fenceIndentedCode("Run:\n\n    - old\n\n      + new\n\nDone."));
    assertEquals("Run:\n\n```\nmake\n```", MarkdownSafe.fenceIndentedCode("Run:\n\n\tmake"));
    assertEquals(
        "Run:\n\n````\ncat\n```\n````\nthen",
        MarkdownSafe.fenceIndentedCode("Run:\n\n  cat\n  ```\nthen"));
  }

  @Test
  void aBlockThatOpensTheTextIsFencedWhole() {
    assertEquals(
        "```\ncall();\n\nresult();\n```",
        MarkdownSafe.fenceIndentedCode("    call();\n\n    result();"));
    assertEquals(
        "```\ncall();\nresult();\n```\nthen",
        MarkdownSafe.fenceIndentedCode("  call();\n  result();\nthen"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"  - one", "  > quoted", "  | a | table |"})
  void aListQuoteOrTableLineEndsABlockIndentedLessThanFourColumns(String line) {
    assertEquals(
        "prose:\n\n```\na short note\n```\n" + line + "\n\nDone.",
        MarkdownSafe.fenceIndentedCode("prose:\n\n  a short note\n" + line + "\n\nDone."));
  }

  @Test
  void aBlockAfterTheListHasEndedIsFenced() {
    assertEquals(
        "- item\n\nA paragraph.\n\n```\ncall();\n```",
        MarkdownSafe.fenceIndentedCode("- item\n\nA paragraph.\n\n  call();"));
  }
}
