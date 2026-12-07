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
package dev.thiagogonzaga.thrillhousebot.review.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class CodeSpansTest {

  @Test
  void aBackslashEndingATextEscapesNothing() {
    assertEquals("a \\` b \\", CodeSpans.selfContained("a ` b \\"));
  }

  @Test
  void aBacktickIsEscapedOnlyWithinThePieceItIsLoneIn() {
    // Read whole, the first backtick opens a span the second closes: only the last is lone.
    assertEquals(
        "Then` backoff to `Client\\`.", CodeSpans.selfContained("Then` backoff to `Client`."));
    // Escaped in the piece a cut left it in, before the join, it pairs with nothing.
    assertEquals(
        "Then\\` backoff to `Client`.",
        CodeSpans.selfContained("Then`") + " backoff to " + CodeSpans.selfContained("`Client`."));
  }

  @Test
  void aPositionInsideACodeSpanMovesToTheEndOfThatSpan() {
    var text = "Adds a `POST /readings` path.";
    var spans = CodeSpans.spans(text);

    assertEquals(text.indexOf(" path."), CodeSpans.endAt(text.indexOf("/readings"), spans));
    assertEquals(text.indexOf(" path."), CodeSpans.endAt(text.indexOf("`POST") + 1, spans));
    assertEquals(6, CodeSpans.endAt(6, spans));
    assertEquals(text.length(), CodeSpans.endAt(text.length(), spans));
    assertTrue(CodeSpans.inside(text.indexOf("/readings"), spans));
    assertFalse(CodeSpans.inside(text.indexOf("`POST"), spans));
    // A run no other run closes opens no span, so no position is inside one.
    assertEquals(9, CodeSpans.endAt(9, CodeSpans.spans("Adds a `POST path.")));
  }

  @Test
  void oneResolvedSpanListAnswersForEverySpanOfTheText() {
    var text = "Adds `etc. one` and `etc. two` handling.";
    var spans = CodeSpans.spans(text);

    assertEquals(2, spans.size());
    assertEquals(text.indexOf(" and"), CodeSpans.endAt(text.indexOf("one"), spans));
    assertEquals(text.indexOf(" handling."), CodeSpans.endAt(text.indexOf("two"), spans));
    assertEquals(text.indexOf(" and"), CodeSpans.endAt(text.indexOf(" and"), spans));
  }

  @Test
  void everyPositionOfATextOfManySpansIsAnsweredInTime() {
    var text = "`a. b` c. ".repeat(50_000);

    var spans = CodeSpans.spans(text);
    var inside =
        assertTimeoutPreemptively(
            Duration.ofSeconds(2),
            () -> {
              var count = 0;
              for (var at = 0; at <= text.length(); at++) {
                count += CodeSpans.inside(at, spans) ? 1 : 0;
              }
              return count;
            });

    assertEquals(50_000, spans.size());
    // Each span holds five positions past its opening backtick: "a. b" and the closing one.
    assertEquals(5 * 50_000, inside);
  }

  @Test
  void spansReadByLineNeverCrossALineBreakOfAnyKind() {
    var text = "a `b\nc` d\r`e` f\r\n`g`";

    assertEquals(
        List.of("`e`", "`g`"),
        CodeSpans.spansByLine(text).stream().map(s -> text.substring(s.start(), s.end())).toList());
    assertEquals(1, CodeSpans.spans("a `b\nc` d").size());

    var separated = "a `b\u2028c` d";
    assertEquals(List.of(), CodeSpans.spansByLine(separated));
    assertEquals(1, CodeSpans.spans(separated).size());
  }
}
