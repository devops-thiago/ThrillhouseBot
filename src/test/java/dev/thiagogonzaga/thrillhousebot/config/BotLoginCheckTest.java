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
package dev.thiagogonzaga.thrillhousebot.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class BotLoginCheckTest {

  private static final String RULE =
      " (counting non-empty entries) must be a GitHub login: ASCII letters, digits, hyphens and"
          + " underscores, optionally followed by [bot], such as octo-reviewer[bot]"
          + " (thrillhousebot.github.bot-logins): ";

  @Test
  void acceptsTheShippedLogins() {
    assertEquals(List.of(), BotLoginCheck.problems(BotIdentity.DEFAULT_LOGINS));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "acme-reviewer[bot]",
        "octocat",
        "machine_acme",
        "Acme-Reviewer[BOT]",
        "acme[Bot]",
        "  acme-reviewer[bot]\t",
        "-acme--reviewer-",
        "a",
        "1234"
      })
  void acceptsAGitHubLogin(String login) {
    assertEquals(List.of(), BotLoginCheck.problems(List.of(login)));
  }

  /** Blank entries are skipped, as {@code BotIdentity} skips them: nothing to refuse. */
  @Test
  void acceptsAnUnsetOrBlankList() {
    assertEquals(List.of(), BotLoginCheck.problems(List.of()));
    assertEquals(List.of(), BotLoginCheck.problems(Arrays.asList(null, "", " ", "\t")));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "acme`x|y[bot]",
        "acme`reviewer",
        "acme|reviewer",
        "acme*reviewer",
        "acme reviewer",
        "@acme",
        "acme[bot]x",
        "[bot]",
        "acme[bot][bot]",
        "acme[bot",
        "acme.reviewer"
      })
  void refusesAnEntryThatIsNotAGitHubLogin(String entry) {
    assertEquals(
        List.of("GITHUB_BOT_LOGINS entry 1" + RULE + entry),
        BotLoginCheck.problems(List.of(entry)));
  }

  /**
   * An empty or null entry is not counted, so the position reads the same whether or not the list
   * still holds the empty item SmallRye drops from {@code a,,b}. An entry of only whitespace, a
   * space or a tab, is not empty: SmallRye keeps it, and it counts.
   */
  @Test
  void namesEachRefusedEntryByItsPositionAmongTheNonEmptyEntries() {
    var logins =
        Arrays.asList("octocat", "", null, " ", "\t", "acme|reviewer", "acme[bot]", "@acme");

    assertEquals(
        List.of(
            "GITHUB_BOT_LOGINS entry 4" + RULE + "acme|reviewer",
            "GITHUB_BOT_LOGINS entry 6" + RULE + "@acme"),
        BotLoginCheck.problems(logins));
  }

  /**
   * A character outside printable ASCII is shown as its code point, so a line break cannot split
   * the start-up message and a refused entry never reads like a valid login.
   */
  @ParameterizedTest
  @MethodSource("enteredAndShown")
  void showsACharacterOutsidePrintableAsciiAsItsCodePoint(String entry, String shown) {
    assertEquals(
        List.of("GITHUB_BOT_LOGINS entry 1" + RULE + shown),
        BotLoginCheck.problems(List.of(entry)));
  }

  /**
   * Each entry and the text its refusal shows. The characters outside printable ASCII are built
   * from their code points, so this source holds none of them: a direction override written out
   * would reorder the lines around it in an editor or a diff.
   */
  static Stream<Arguments> enteredAndShown() {
    return Stream.of(
        Arguments.of("acme\nreviewer[bot]", "acme<U+000A>reviewer[bot]"),
        Arguments.of("acme\r\n[bot]", "acme<U+000D><U+000A>[bot]"),
        Arguments.of("acme[bot]" + Character.toString(0x00A0), "acme[bot]<U+00A0>"),
        Arguments.of(Character.toString(0x200B), "<U+200B>"),
        Arguments.of("acm" + Character.toString(0x00E9), "acm<U+00E9>"),
        Arguments.of(Character.toString(0x0430) + "cme[bot]", "<U+0430>cme[bot]"),
        Arguments.of("acme" + Character.toString(0x202E) + "tob[", "acme<U+202E>tob["),
        Arguments.of("acme" + Character.toString(0x1F600), "acme<U+1F600>"),
        // The ends of printable ASCII: the tilde is written as it is, DEL after it is not.
        Arguments.of("acme~x", "acme~x"),
        Arguments.of("acme" + Character.toString(0x7F) + "x", "acme<U+007F>x"),
        Arguments.of("acme  reviewer", "acme reviewer"));
  }
}
