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

import dev.thiagogonzaga.thrillhousebot.review.ai.CodeSpans;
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
 *
 * <p>Only a word standing on its own is prose (#1679). A word inside a code span or a fenced block,
 * one joined by an underscore or a digit to what is beside it ({@code is_active}, {@code utf8}),
 * one joined by a dot or a hyphen to a letter or a digit ({@code to.json}, "e.g.", "to-do"), one
 * opening a call ({@code foo(}) and a run of two or more capitals ("NOT", "OS"), which names
 * something, are code, and none of them is a marker.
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
   * The language {@code text} reads as, each of its characters read once ({@link Markers}). A
   * combining mark stays with the letter it follows, and the word is composed before the lists, so
   * a decomposed "não" is the marker "não".
   */
  static ProseLanguage of(CharSequence text) {
    var markers = Markers.of(text);
    var portuguese = markers.portuguese.size();
    var english = markers.english.size();
    if (portuguese >= MIN_MARKERS && portuguese > english) {
      return PORTUGUESE;
    }
    if (english >= MIN_MARKERS && english > portuguese) {
      return ENGLISH;
    }
    return UNKNOWN;
  }

  /**
   * The language a citation must be in to be judged against the issue of the linked-issue {@code
   * section}, in a pt-BR review: the language whose markers the issue's own prose ({@link
   * #issueProse}) holds more of, however few, and {@link #UNKNOWN}, which judges a citation in
   * either language, when it holds as many of each (most often none).
   *
   * <p>So an issue too short for {@link #of} to tell is read in the language it leans to. "Retry
   * failed charges up to three times." holds one English marker and no Portuguese one, so an
   * English citation is judged against it as in an English review (#1676), and a Portuguese one is
   * not, since a faithful translation shares too few words with it to be told from an invented
   * criterion. "Leituras com valor negativo são rejeitadas." leans Portuguese the same way: the
   * lists leave out the short words a terse Portuguese issue is mostly made of ("o", "de", "com").
   * An issue with no marker at all ("Rejeitar valores negativos") gives no reason to doubt either
   * reading, and a citation it holds word for word stays grounded in it.
   */
  static ProseLanguage ofIssue(String section) {
    var markers = Markers.of(issueProse(section));
    var portuguese = markers.portuguese.size();
    var english = markers.english.size();
    if (portuguese == english) {
      return UNKNOWN;
    }
    return portuguese > english ? PORTUGUESE : ENGLISH;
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
   * The different markers of each language a text holds (#1679). The text is read once, a line at a
   * time: each character is read into the line, and the line is then read for its words, so no
   * character of the text is read twice. A line inside a fenced block, or one opening or closing
   * it, holds no word: a block opens at three or more backticks or tildes after at most three
   * blanks (a run of backticks with another backtick after it on its line is a code span instead),
   * and closes at a line opening the same way with as many of the same mark at least. In other
   * lines a code span holds no word ({@link CodeSpans#spans}, so a backtick that nothing closes on
   * its line opens none), and only a word that stands on its own ({@link #standsAlone}) is looked
   * up.
   */
  private static final class Markers {
    private final Set<String> portuguese = new HashSet<>();
    private final Set<String> english = new HashSet<>();

    /** The mark of the fenced block the line read last is inside of; 0 outside one. */
    private char fence;

    /** How many marks opened that block. */
    private int fenceLength;

    static Markers of(CharSequence text) {
      var markers = new Markers();
      var line = new StringBuilder();
      var length = text.length();
      for (var i = 0; i < length; i++) {
        var c = text.charAt(i);
        if (c == '\n') {
          markers.line(line.toString());
          line.setLength(0);
        } else {
          line.append(c);
        }
      }
      markers.line(line.toString());
      return markers;
    }

    /** Reads one line: a fence opens or closes a block, a line outside one is read for words. */
    private void line(String line) {
      var at = 0;
      while (at < line.length() && at < 3 && line.charAt(at) == ' ') {
        at++;
      }
      var mark = at < line.length() ? line.charAt(at) : ' ';
      var run = at;
      while (run < line.length() && line.charAt(run) == mark) {
        run++;
      }
      var opensFence =
          (mark == '~' || (mark == '`' && line.indexOf('`', run) < 0)) && run - at >= 3;
      if (fence != 0) {
        if (opensFence && mark == fence && run - at >= fenceLength) {
          fence = 0;
        }
      } else if (opensFence) {
        fence = mark;
        fenceLength = run - at;
      } else {
        words(line);
      }
    }

    /** Counts each word of {@code line} outside its code spans that stands on its own. */
    private void words(String line) {
      var spans = CodeSpans.spans(line);
      var span = 0;
      var i = 0;
      while (i < line.length()) {
        if (span < spans.size() && i >= spans.get(span).start()) {
          i = spans.get(span++).end();
          continue;
        }
        var end = span < spans.size() ? spans.get(span).start() : line.length();
        var symbol = line.codePointAt(i);
        if (!isLetter(Character.getType(symbol))) {
          i += Character.charCount(symbol);
          continue;
        }
        var start = i;
        var letters = 0;
        var capitals = 0;
        while (i < end) {
          symbol = line.codePointAt(i);
          var type = Character.getType(symbol);
          if (isLetter(type)) {
            letters++;
            capitals += type == Character.UPPERCASE_LETTER ? 1 : 0;
          } else if (!isMark(type)) {
            break;
          }
          i += Character.charCount(symbol);
        }
        // A run of capitals names something ("NOT", "OS"); one capital opens a sentence ("É").
        if ((letters == 1 || capitals < letters) && standsAlone(line, start, i)) {
          count(line.substring(start, i));
        }
      }
    }

    /**
     * Counts {@code word} once it is composed, so a decomposed "não" is the marker "não". An accent
     * inside a name ("José") stays part of that word and is not a marker on its own.
     */
    private void count(String word) {
      var composed = Normalizer.normalize(word, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
      if (PORTUGUESE_MARKERS.contains(composed)) {
        portuguese.add(composed);
      } else if (ENGLISH_MARKERS.contains(composed)) {
        english.add(composed);
      }
    }
  }

  /**
   * Whether the word {@code [start, end)} of {@code line} stands on its own: no underscore or digit
   * on either side of it, no dot or hyphen between it and a letter or a digit, and no opening
   * parenthesis right after it. Otherwise it is a part of an identifier ({@code is_active}, {@code
   * utf8}), of a dotted or hyphenated name ({@code to.json}, "e.g.", "to-do") or a call ({@code
   * foo(}).
   */
  private static boolean standsAlone(String line, int start, int end) {
    var before = start > 0 ? line.codePointBefore(start) : ' ';
    var after = end < line.length() ? line.codePointAt(end) : ' ';
    var joinedBefore =
        isConnector(before) && start > 1 && isLetterOrDigit(line.codePointBefore(start - 1));
    var joinedAfter =
        isConnector(after) && end + 1 < line.length() && isLetterOrDigit(line.codePointAt(end + 1));
    return !joins(before) && !joins(after) && after != '(' && !joinedBefore && !joinedAfter;
  }

  /** An underscore or a digit, which make the letters beside them a part of an identifier. */
  private static boolean joins(int symbol) {
    return symbol == '_' || Character.isDigit(symbol);
  }

  /** A dot or a hyphen, which join the letters or digits on either side into one name. */
  private static boolean isConnector(int symbol) {
    return symbol == '.' || symbol == '-';
  }

  /** A letter, a digit, or a combining mark, which is part of the letter it follows. */
  private static boolean isLetterOrDigit(int symbol) {
    return Character.isLetterOrDigit(symbol) || isMark(Character.getType(symbol));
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
