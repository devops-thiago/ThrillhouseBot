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

import java.time.Duration;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * {@link EvidenceText#cut} always returns: a text that opens with one character drawn from more
 * {@code char}s than the room holds has no boundary to end at, and is cut between two code points
 * rather than not at all.
 */
class EvidenceTextTest {

  private static final int LIMIT = LinkedIssueCriteria.MAX_EVIDENCE_CHARS;

  /** One sign joined to the next by a zero-width joiner. */
  private static final String JOINED = "👩‍";

  private static List<String> overLongCharacters() {
    return List.of(
        "a" + "́".repeat(300),
        "́".repeat(300),
        JOINED.repeat(120) + "👩",
        "👍" + "🏽".repeat(150),
        "`".repeat(150) + "́".repeat(300) + "`".repeat(150));
  }

  @Test
  void aCharacterLongerThanTheRoomIsCutBetweenTwoCodePoints() {
    for (var text : overLongCharacters()) {
      for (var tail : List.of("", " and then some words follow")) {
        var shown = EvidenceText.cut(text + tail, LIMIT);

        assertTrue(shown.endsWith("…"), shown);
        assertTrue(shown.length() <= LIMIT && shown.length() >= LIMIT * 6 / 10, shown);
        assertFalse(Character.isHighSurrogate(shown.charAt(shown.length() - 2)), shown);
        assertFalse(shown.contains("`"), shown);
      }
    }
  }

  @Test
  void anyTextIsCutInTimeWhateverItOpensWith() {
    var parts =
        List.of("word ", "`code` ", "``a ` b`` ", "&amp; ", "x".repeat(80), "é", "`", " - ");
    var random = new Random(1581);

    for (var sample = 0; sample < 2000; sample++) {
      var text = new StringBuilder();
      if (random.nextInt(3) == 0) {
        var opening = overLongCharacters();
        text.append(opening.get(random.nextInt(opening.size())));
      }
      while (text.length() < LIMIT + 2 + random.nextInt(LIMIT)) {
        text.append(parts.get(random.nextInt(parts.size())));
      }
      var whole = EvidenceText.selfContained(text.toString().strip());

      var shown =
          assertTimeoutPreemptively(Duration.ofSeconds(5), () -> EvidenceText.cut(whole, LIMIT));

      assertTrue(shown.endsWith("…"), whole + "\n=> " + shown);
      assertTrue(shown.length() <= LIMIT, whole + "\n=> " + shown);
      assertTrue(shown.length() >= LIMIT * 6 / 10, whole + "\n=> " + shown);
      assertFalse(Character.isHighSurrogate(shown.charAt(shown.length() - 2)), shown);
    }
  }

  @Test
  void aTextThatFitsOnceItsBackticksAreGoneIsShownWholeAsText() {
    var run = "`".repeat(LIMIT);

    assertEquals("short", EvidenceText.cut(run + "short" + run, LIMIT));
    // The backslash that escaped a backtick goes with it.
    assertEquals(
        "a tick b", EvidenceText.cut(run + "a \\`tick\\` b" + run, LIMIT).replace("  ", " "));
  }

  @Test
  void aLimitWithNoRoomForTextGivesTheEllipsisOrNothing() {
    assertEquals("", EvidenceText.cut("some words", 0));
    assertEquals("…", EvidenceText.cut("some words", 1));
  }

  @Test
  void aBackslashEndingATextEscapesNothing() {
    assertEquals("a \\` b \\", EvidenceText.selfContained("a ` b \\"));
  }

  @Test
  void aPositionInsideACodeSpanMovesToTheEndOfThatSpan() {
    var text = "Adds a `POST /readings` path.";
    var spans = EvidenceText.spans(text);

    assertEquals(text.indexOf(" path."), EvidenceText.spanEndAt(text.indexOf("/readings"), spans));
    assertEquals(text.indexOf(" path."), EvidenceText.spanEndAt(text.indexOf("`POST") + 1, spans));
    assertEquals(6, EvidenceText.spanEndAt(6, spans));
    assertEquals(text.length(), EvidenceText.spanEndAt(text.length(), spans));
    // A run no other run closes opens no span, so no position is inside one.
    assertEquals(9, EvidenceText.spanEndAt(9, EvidenceText.spans("Adds a `POST path.")));
  }

  @Test
  void oneResolvedSpanListAnswersForEverySpanOfTheText() {
    var text = "Adds `etc. one` and `etc. two` handling.";
    var spans = EvidenceText.spans(text);

    assertEquals(2, spans.size());
    assertEquals(text.indexOf(" and"), EvidenceText.spanEndAt(text.indexOf("one"), spans));
    assertEquals(text.indexOf(" handling."), EvidenceText.spanEndAt(text.indexOf("two"), spans));
  }

  @Test
  void aCutNeverFallsBetweenABackslashAndWhatItEscapes() {
    // The room ends right after the backslash; a lone one would escape the ellipsis.
    assertEquals("aaaaaaaaa…", EvidenceText.cut("a".repeat(9) + "\\`" + "b".repeat(20), 11));
    assertEquals("aaaaaaaa\\\\…", EvidenceText.cut("a".repeat(8) + "\\\\`" + "b".repeat(20), 11));
  }
}
