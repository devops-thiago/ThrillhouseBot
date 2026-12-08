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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * How the texts that name the bot escape a name that holds markup: markdown prose writes it as
 * {@link BrandChrome#proseName} does, plain text as it is, and each chat format as it escapes text.
 */
class BotNameEscapingTest {

  /** A login whose name holds a character markdown would read as the start of a tag. */
  private static final BotIdentity TAG = BotIdentity.of("acme<x[bot]");

  private static final String ESCAPED = "Acme&lt;x";

  private static final String RAW = "Acme<x";

  static Stream<Arguments> markdownTexts() {
    return Stream.of(
        surface("command replies", BotNameReplies::commandReplies),
        surface("/learnings", BotNameReplies::learnings),
        surface("suggestion commands", BotNameReplies::generatorReplies),
        surface("/fix replies", BotNameReplies::fixReplies),
        surface("dismissal reasons", BotNameReplies::dismissalReasons),
        surface("file-level finding note", BotNameReplies::fileLevelNote),
        surface("review bodies", BotNameReplies::reviewBodies),
        surface("failure notice", BotNameCensus::failureNotice));
  }

  private static Arguments surface(String name, Function<BotIdentity, String> render) {
    return Arguments.of(name, render);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("markdownTexts")
  void markdownProseWritesTheNameEscaped(String surface, Function<BotIdentity, String> render) {
    var text = render.apply(TAG);

    assertTrue(text.contains(ESCAPED), text);
    assertFalse(text.contains(RAW), text);
  }

  /** GitHub shows a label's description as plain text, so it takes the name as it is. */
  @Test
  void theLabelsCommentEscapesTheNameAndTheLabelDescriptionKeepsIt() {
    var text = BotNameReplies.labels(TAG);
    var description = text.substring(text.lastIndexOf("\n\n") + 2);

    assertTrue(text.substring(0, text.lastIndexOf("\n\n")).contains(ESCAPED), text);
    assertEquals("Added by " + RAW, description);
  }

  /** Slack escapes the name as an entity, Discord with a backslash. */
  @Test
  void eachChatHeadlineEscapesTheNameAsItsFormatEscapesText() {
    var text = BotNameReplies.chatHeadlines(TAG);

    assertTrue(text.contains("{\"text\":\"" + ESCAPED + " review of "), text);
    assertTrue(text.contains("{\"content\":\"Acme\\\\<x review of "), text);
    assertFalse(text.contains(RAW), text);
  }
}
