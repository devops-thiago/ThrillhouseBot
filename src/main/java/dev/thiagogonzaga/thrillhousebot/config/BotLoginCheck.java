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

import dev.thiagogonzaga.thrillhousebot.LogSafe;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Refuses a {@code GITHUB_BOT_LOGINS} entry that is not shaped like a GitHub login. The bot writes
 * its own mention, the first login with its {@code [bot]} suffix removed, inside code spans of the
 * comments it posts, and most of those places do not escape it, so a backtick, a pipe or another
 * markdown character in a login would break that text. No GitHub login holds one, so the check
 * refuses only entries no account can have.
 *
 * <p>An entry is judged as {@link BotIdentity} reads it: stripped, and skipped when blank. No
 * length or hyphen placement is enforced, so an older login GitHub no longer issues still passes,
 * and the underscore is there for the {@code _shortcode} logins of Enterprise Managed Users.
 */
final class BotLoginCheck {

  /**
   * ASCII letters, digits, underscores ({@code \w} without Unicode classes) and hyphens, then an
   * optional {@code [bot]} in any case. Without {@code UNICODE_CASE} the case-insensitive flag
   * folds ASCII letters only, so it widens neither part to other scripts. No character of the first
   * class can start the suffix, so the possessive run gives up no match.
   */
  private static final Pattern LOGIN =
      Pattern.compile("[\\w-]++(?:\\[bot\\])?", Pattern.CASE_INSENSITIVE);

  private static final String RULE =
      " (counting non-empty entries) must be a GitHub login: ASCII letters, digits, hyphens and"
          + " underscores, optionally followed by [bot], such as octo-reviewer[bot]"
          + " (thrillhousebot.github.bot-logins): ";

  private BotLoginCheck() {}

  /**
   * One problem for each entry of {@code logins} that is not a GitHub login, naming it by its
   * position among the non-empty entries and showing it.
   *
   * <p>SmallRye drops an empty item, such as the one between two adjacent commas, before the list
   * arrives here, so the position cannot be counted over what the operator wrote. An empty entry is
   * left out of the count here too, so the message says the same whichever way the list was built.
   * An entry of only whitespace, such as a space or a tab, is not empty: SmallRye keeps it, so it
   * counts, and it is then skipped as blank.
   */
  static List<String> problems(List<String> logins) {
    var entries = logins.stream().filter(entry -> entry != null && !entry.isEmpty()).toList();
    var problems = new ArrayList<String>();
    for (var position = 1; position <= entries.size(); position++) {
      var login = entries.get(position - 1).strip();
      if (!login.isEmpty() && !LOGIN.matcher(login).matches()) {
        problems.add("GITHUB_BOT_LOGINS entry " + position + RULE + shown(login));
      }
    }
    return problems;
  }

  /**
   * The entry as a refusal shows it: printable ASCII as written, and any other character as its
   * code point, such as {@code <U+00A0>} for a no-break space. A character that is invisible, that
   * looks like an ASCII letter, or that {@link LogSafe#oneLine} would turn into a space is still
   * seen where it is, and the result goes through {@code LogSafe} like any value a log line holds.
   */
  private static String shown(String login) {
    return LogSafe.oneLine(
        login
            .codePoints()
            .mapToObj(
                character ->
                    character >= ' ' && character <= '~'
                        ? Character.toString(character)
                        : "<U+%04X>".formatted(character))
            .collect(Collectors.joining()));
  }
}
