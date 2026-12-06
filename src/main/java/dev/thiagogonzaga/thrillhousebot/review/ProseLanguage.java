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

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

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

  /** A word, as the markers are read. */
  private static final Pattern WORD = Pattern.compile("\\p{L}++");

  /** The language {@code text} reads as; one pass over it. */
  static ProseLanguage of(CharSequence text) {
    if (text == null) {
      return UNKNOWN;
    }
    var portuguese = new HashSet<String>();
    var english = new HashSet<String>();
    var words = WORD.matcher(text);
    while (words.find()) {
      var word = words.group().toLowerCase(Locale.ROOT);
      if (PORTUGUESE_MARKERS.contains(word)) {
        portuguese.add(word);
      } else if (ENGLISH_MARKERS.contains(word)) {
        english.add(word);
      }
    }
    if (portuguese.size() >= MIN_MARKERS && portuguese.size() > english.size()) {
      return PORTUGUESE;
    }
    if (english.size() >= MIN_MARKERS && english.size() > portuguese.size()) {
      return ENGLISH;
    }
    return UNKNOWN;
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
