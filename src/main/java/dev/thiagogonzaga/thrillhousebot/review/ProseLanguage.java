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

import java.text.Normalizer;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Which of the review languages a piece of prose is written in, told by its function words alone
 * (#1653): with {@code review.language: pt-BR} a criterion is judged only against an issue written
 * in its own language, since a faithful translation shares too few words with the issue to be told
 * from an invented criterion.
 *
 * <p>A text is Portuguese when it holds at least {@link #MIN_MARKERS} different Portuguese function
 * words and more of them than English ones, English the other way round, and neither when it is too
 * short to tell. Only words no text of the other language uses as a word count: "dos", "das",
 * "uma", "por", "sem" and "mais" are English words or acronyms too ("DoS", "SEM"), and an accented
 * letter is no marker at all ("Reported by José").
 */
enum ProseLanguage {
  ENGLISH,
  PORTUGUESE,
  UNKNOWN;

  /** How many different function words of a language a text needs to be read as written in it. */
  static final int MIN_MARKERS = 2;

  private static final Set<String> PORTUGUESE_MARKERS =
      Set.of(
          "que", "não", "nao", "são", "sao", "é", "está", "estão", "foi", "foram", "pode", "podem",
          "deve", "devem", "deveria", "quando", "cada", "nenhum", "nenhuma", "também", "isso",
          "este", "esta", "essa", "esse", "ainda", "pois", "porque", "então", "após", "até", "já",
          "você", "pelo", "pela", "pelos", "pelas", "nunca", "apenas", "onde");

  private static final Set<String> ENGLISH_MARKERS =
      Set.of(
          "the", "and", "of", "is", "are", "was", "were", "to", "with", "that", "this", "be", "by",
          "from", "it", "its", "not", "an", "on", "at", "when", "which", "should", "must", "have",
          "has", "in", "or", "but", "will", "can", "against", "than", "into");

  /**
   * The language {@code text} reads as, in one pass. A combining mark stays with the letter it
   * follows, and the word is composed before the lists, so a decomposed "não" is the marker "não".
   */
  static ProseLanguage of(CharSequence text) {
    var portuguese = new HashSet<String>();
    var english = new HashSet<String>();
    var word = new StringBuilder();
    var length = text.length();
    var i = 0;
    while (i < length) {
      var symbol = Character.codePointAt(text, i);
      var type = Character.getType(symbol);
      if (isLetter(type) || (isMark(type) && !word.isEmpty())) {
        word.appendCodePoint(symbol);
      } else if (!word.isEmpty()) {
        count(word, portuguese, english);
        word.setLength(0);
      }
      i += Character.charCount(symbol);
    }
    if (!word.isEmpty()) {
      count(word, portuguese, english);
    }
    if (portuguese.size() >= MIN_MARKERS && portuguese.size() > english.size()) {
      return PORTUGUESE;
    }
    if (english.size() >= MIN_MARKERS && english.size() > portuguese.size()) {
      return ENGLISH;
    }
    return UNKNOWN;
  }

  /** A Unicode letter, the categories {@code \p{L}} names. */
  private static boolean isLetter(int type) {
    return type == Character.UPPERCASE_LETTER
        || type == Character.LOWERCASE_LETTER
        || type == Character.TITLECASE_LETTER
        || type == Character.MODIFIER_LETTER
        || type == Character.OTHER_LETTER;
  }

  /** A combining mark, so a decomposed accent stays on the letter it follows. */
  private static boolean isMark(int type) {
    return type == Character.NON_SPACING_MARK
        || type == Character.ENCLOSING_MARK
        || type == Character.COMBINING_SPACING_MARK;
  }

  /**
   * Counts {@code word} once it is composed, so a decomposed "não" is the marker "não". An accent
   * inside a name ("José") stays part of that word and is not a marker on its own.
   */
  private static void count(StringBuilder word, Set<String> portuguese, Set<String> english) {
    var composed = Normalizer.normalize(word, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    if (PORTUGUESE_MARKERS.contains(composed)) {
      portuguese.add(composed);
    } else if (ENGLISH_MARKERS.contains(composed)) {
      english.add(composed);
    }
  }

  /** Whether {@code other} is a known language different from this known one. */
  boolean differsFrom(ProseLanguage other) {
    return this != UNKNOWN && other != UNKNOWN && this != other;
  }

  /** This language, or {@code fallback} when this one could not be told. */
  ProseLanguage or(ProseLanguage fallback) {
    return this == UNKNOWN ? fallback : this;
  }

  /**
   * The issue's own prose in a linked-issue section: without the lines the bot writes around it
   * ("Issues this pull request is linked to", "Linked by", "Acceptance criteria (from the issue)",
   * "Issue body"), which are English whatever the issue's language.
   */
  static String issueProse(String section) {
    var prose = new StringBuilder(section.length());
    for (var line : section.split("\n", -1)) {
      var stripped = line.strip();
      if (!stripped.startsWith(TicketContextResolver.LINKED_HEADER.strip())
          && !stripped.startsWith("Linked by:")
          && !stripped.equals(TicketContextResolver.CRITERIA_HEADING)
          && !stripped.equals(TicketContextResolver.NO_CRITERIA)
          && !stripped.equals("Issue body:")
          && !stripped.equals(TicketContextResolver.TRUNCATION_NOTE)) {
        prose.append(line).append('\n');
      }
    }
    return prose.toString();
  }
}
