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
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * How the texts that name the bot escape a name that holds markup: markdown prose writes it as
 * {@link BrandChrome#proseName} does, plain text as it is, and each chat format as it escapes text.
 * Each text is rendered through the code that posts it, as {@link BotNameReplies} and {@link
 * BotNameCensus} render it for the census.
 */
class BotNameEscapingTest {

  /**
   * A login the start-up check accepts whose name ends in an underscore, which markdown would pair
   * with another underscore of a sentence as emphasis.
   */
  private static final BotIdentity UNDERSCORE = BotIdentity.of("acme_[bot]");

  private static final String ESCAPED = "Acme\\_";

  private static final String RAW = "Acme_";

  /** A login whose name holds a character markdown would read as the start of a tag. */
  private static final BotIdentity TAG = BotIdentity.of("acme<x[bot]");

  /**
   * A heading with the icon: an HTML block, which markdown does not read and where a backslash
   * would show, so it keeps the name as written.
   */
  private static final Pattern ICON_HEADING = Pattern.compile("<h([1-6])>.*</h\\1>");

  static Stream<Arguments> markdownTexts() {
    return Stream.of(
        surface("command replies", BotNameReplies::commandReplies),
        surface("commands on a paused pull request", BotNameReplies::pausedReplies),
        surface("/resolve outcomes", BotNameReplies::resolveReplies),
        surface("/learnings", BotNameReplies::learnings),
        surface("suggestion commands", BotNameReplies::generatorReplies),
        surface("/fix replies", BotNameReplies::fixReplies),
        surface("dismissal reasons", BotNameReplies::dismissalReasons),
        surface("file-level finding note", BotNameReplies::fileLevelNote),
        surface("review bodies", BotNameReplies::reviewBodies),
        surface("review bodies listing findings", BotNameReplies::listingBodies),
        surface("failure notice", BotNameCensus::failureNotice),
        surface(
            "failure notices of a cut or oversized review", BotNameReplies::lengthFailureNotices),
        surface("summary of a round with findings", BotNameCensus::findingsSummary),
        surface(
            "summary of a round with findings, without the agent block",
            BotNameCensus::findingsSummaryWithoutAgentBlock),
        surface("summary of a clean round", BotNameCensus::cleanSummary));
  }

  private static Arguments surface(String name, Function<BotIdentity, String> render) {
    return Arguments.of(name, render);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("markdownTexts")
  void markdownProseWritesTheNameEscaped(String surface, Function<BotIdentity, String> render) {
    var text = render.apply(UNDERSCORE);

    assertTrue(text.contains(ESCAPED), text);
    assertFalse(outsideIconHeadings(text).contains(RAW), text);
  }

  /** GitHub shows a label's description as plain text, so it takes the name as it is. */
  @Test
  void theLabelsCommentEscapesTheNameAndTheLabelDescriptionKeepsIt() {
    var text = BotNameReplies.labels(UNDERSCORE);
    var description = text.substring(text.lastIndexOf("\n\n") + 2);

    assertTrue(text.substring(0, text.lastIndexOf("\n\n")).contains(ESCAPED), text);
    assertEquals("Added by " + RAW, description);
  }

  /** Slack escapes a tag's bracket as an entity, Discord with a backslash. */
  @Test
  void eachChatHeadlineEscapesTheNameAsItsFormatEscapesText() {
    var text = BotNameReplies.chatHeadlines(TAG);

    assertTrue(text.contains("{\"text\":\"Acme&lt;x review of "), text);
    assertTrue(text.contains("{\"content\":\"Acme\\\\<x review of "), text);
    assertFalse(text.contains("Acme<x"), text);
  }

  /**
   * Slack's escape covers only {@code &}, {@code <} and {@code >}, so Slack gets the name as
   * written; how Slack shows an underscore at an end of it is not checked here. Discord's own
   * escape puts a backslash before it, once.
   */
  @Test
  void slackGetsAnUnderscoreAsWrittenAndDiscordEscapesIt() {
    var text = BotNameReplies.chatHeadlines(UNDERSCORE);

    assertTrue(text.contains("{\"text\":\"Acme_ review of "), text);
    assertTrue(text.contains("{\"content\":\"Acme\\\\_ review of "), text);
  }

  /** {@code text} without the lines that are a heading with the icon. */
  private static String outsideIconHeadings(String text) {
    return text.lines()
        .filter(line -> !ICON_HEADING.matcher(line).matches())
        .collect(Collectors.joining("\n"));
  }
}
