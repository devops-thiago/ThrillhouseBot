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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import java.util.regex.Pattern;

/**
 * How the brand is spelt where it stands in a text, for {@link BotNameSpellingTest}: a literal of
 * the sources, or a posted text the census reads.
 */
final class BotNameSpelling {

  /** The product's name, which the shipped logins are named by. */
  static final String PRODUCT_NAME = "ThrillhouseBot";

  static final Pattern BRAND = Pattern.compile("thrillhouse", Pattern.CASE_INSENSITIVE);

  static final int BRAND_LENGTH = "thrillhouse".length();

  static final String TAGLINE = "Everything's coming up Thrillhouse!";

  /** Where the brand starts in {@link #TAGLINE}. */
  private static final int TAGLINE_BRAND = TAGLINE.lastIndexOf("Thrillhouse");

  /**
   * The machine forms read where the brand starts, each before the lower-case letter of a name: a
   * config key or file name ({@code thrillhousebot.review}, {@code thrillhousebot.yml}), a marker
   * or manifest name ({@code thrillhousebot:summary}), a metric or cookie name ({@code
   * thrillhouse.reviews}, {@code thrillhouse_session}), an environment variable ({@code
   * THRILLHOUSEBOT_AI}) and the fence around untrusted prompt data.
   */
  private static final Pattern MACHINE_FORM =
      Pattern.compile(
          "(?:thrillhousebot|thrillhouse-bot)[.:][a-z]|thrillhouse[._][a-z]|THRILLHOUSEBOT_[A-Z]"
              + "|THRILLHOUSEBOT-UNTRUSTED-DATA-");

  /** The opening of the outgoing webhook's headers, such as {@code X-Thrillhousebot-Event}. */
  private static final String HEADER_PREFIX = "X-Thrillhousebot-";

  /** How a hidden marker names the bot, read where a literal ends with its opening. */
  private static final String MARKER_SLUG = "thrillhousebot:";

  /** The namespace of the branches {@code /fix} pushes. */
  private static final String BRANCH_NAMESPACE = "thrillhousebot/";

  private static final String BOT_SUFFIX = "[bot]";

  private BotNameSpelling() {}

  /** How the brand is spelt where a match of {@link #BRAND} starts. */
  enum Spelling {
    /** After an {@code @}: posted text takes a mention from the installation's logins. */
    MENTION,
    /**
     * A shipped identity written out: a default login, or a default slug in any case as the whole
     * literal, the product's name among them. A second producer of the name compares a mention with
     * these, so each one is listed.
     */
    IDENTITY,
    /** Exactly the product's name. */
    NAME,
    /** The celebration line of a clean review. */
    TAGLINE,
    /**
     * A {@link BotNameSpelling#MACHINE_FORM}, a webhook header or an address under {@code
     * /ThrillhouseBot}.
     */
    MACHINE,
    /** Anything else, such as {@code Thrillhousebot} or {@code THRILLHOUSEBOT} in prose. */
    OTHER
  }

  static Spelling spellingAt(String text, int at) {
    var before = charBefore(text, at);
    if (before == '@') {
      return Spelling.MENTION;
    }
    if (isWordCharacter(before)) {
      return Spelling.OTHER;
    }
    if (isShippedIdentity(text, at)) {
      return Spelling.IDENTITY;
    }
    if (text.startsWith(TAGLINE, at - TAGLINE_BRAND)) {
      return Spelling.TAGLINE;
    }
    if (isMachineForm(text, at, before)) {
      return Spelling.MACHINE;
    }
    return isName(text, at) ? Spelling.NAME : Spelling.OTHER;
  }

  /**
   * The character the compiler puts before {@code at}: a text block's line that ends in a backslash
   * is joined to the next one with its indent, and {@code \\u0040} is an {@code @}.
   */
  private static char charBefore(String text, int at) {
    var joined = at;
    while (joined > 0 && (text.charAt(joined - 1) == ' ' || text.charAt(joined - 1) == '\t')) {
      joined--;
    }
    var end = joined > 0 && text.charAt(joined - 1) == '\n' ? joined - 1 : -1;
    if (end > 0 && text.charAt(end - 1) == '\r') {
      end--;
    }
    var before = end > 0 && escapes(text, end - 1) ? end - 1 : at;
    if (text.startsWith("\\u0040", before - 6) && escapes(text, before - 6)) {
      return '@';
    }
    return before == 0 ? ' ' : text.charAt(before - 1);
  }

  /** Whether the backslash at {@code index} starts an escape: one of an odd run of them. */
  private static boolean escapes(String text, int index) {
    var start = index;
    while (start > 0 && text.charAt(start - 1) == '\\') {
      start--;
    }
    return text.charAt(index) == '\\' && (index - start) % 2 == 0;
  }

  /** A default login at {@code at}, or a default slug in any case that is all of {@code text}. */
  private static boolean isShippedIdentity(String text, int at) {
    return BotIdentity.DEFAULT_LOGINS.stream()
        .anyMatch(
            login ->
                text.regionMatches(true, at, login, 0, login.length())
                    || at == 0
                        && text.length() == login.length() - BOT_SUFFIX.length()
                        && login.regionMatches(true, 0, text, 0, text.length()));
  }

  private static boolean isMachineForm(String text, int at, char before) {
    return MACHINE_FORM.matcher(text).region(at, text.length()).lookingAt()
        || isMarkerOpening(text, at)
        || isBranchPath(text, at, before)
        || isHeader(text, at)
        || before == '/' && text.startsWith(PRODUCT_NAME + "/", at);
  }

  /** {@code <!-- thrillhousebot:} or {@code <!-- /thrillhousebot:} ending the literal. */
  private static boolean isMarkerOpening(String text, int at) {
    return text.length() == at + MARKER_SLUG.length()
        && text.startsWith(MARKER_SLUG, at)
        && (text.startsWith("<!-- ", at - 5) || text.startsWith("<!-- /", at - 6));
  }

  /** The {@code thrillhousebot/} branch namespace, alone or as a segment before a placeholder. */
  private static boolean isBranchPath(String text, int at, char before) {
    var end = at + BRANCH_NAMESPACE.length();
    return text.startsWith(BRANCH_NAMESPACE, at)
        && (at == 0 || before == '/')
        && (end == text.length() || text.charAt(end) == '{');
  }

  private static boolean isHeader(String text, int at) {
    var end = at - 2 + HEADER_PREFIX.length();
    return text.startsWith(HEADER_PREFIX, at - 2)
        && end < text.length()
        && Character.isUpperCase(text.charAt(end));
  }

  private static boolean isName(String text, int at) {
    var end = at + PRODUCT_NAME.length();
    return text.startsWith(PRODUCT_NAME, at)
        && (end == text.length() || !isNameCharacter(text.charAt(end)));
  }

  static boolean isWordCharacter(char character) {
    return Character.isLetterOrDigit(character) || character == '_';
  }

  static boolean isNameCharacter(char character) {
    return isWordCharacter(character) || character == '-';
  }

  /** Whether {@code fragment} occurs in {@code text} around all of {@code [start, end)}. */
  static boolean spans(String text, String fragment, int start, int end) {
    for (var from = text.indexOf(fragment); from >= 0; from = text.indexOf(fragment, from + 1)) {
      if (from <= start && end <= from + fragment.length()) {
        return true;
      }
    }
    return false;
  }

  static String excerpt(String text, int start, int end) {
    return text.substring(Math.max(0, start - 30), Math.min(text.length(), end + 30))
        .replace("\n", "\\n");
  }
}
