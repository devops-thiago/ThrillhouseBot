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
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The words of one sentence as {@link HedgedSentence} compares them: in lower case, without accents
 * or emphasis, each with where it starts in the sentence. An accent goes however it is written, on
 * its letter or as a combining mark after it, so "não" is one word in both forms (#1653). A comma,
 * a semicolon, a colon, a dash ({@link #DASH}) and a parenthesis on its own are words too. "isn't"
 * reads as "is not", "can't" as "cannot" and an issue reference ("owner/repo#12") as "#".
 *
 * @param words the words, in order
 * @param starts where each one starts in the sentence
 */
record PlainWords(List<String> words, List<Integer> starts) {

  /** How every dash that parts two clauses reads: "—", "–", "--" and a hyphen between blanks. */
  static final String DASH = "—";

  /** Marks that are no part of a word: emphasis, quotes, a stray backtick, "!" and "?". */
  private static final String DROPPED = "*\"“”`!?[]…";

  /** An issue reference as one word, with its possessive. */
  private static final Pattern REFERENCE = Pattern.compile("[\\w./-]*+#\\d++('s)?+");

  /** {@code text}, one sentence with its code spans and quotes masked, as words. */
  static PlainWords of(String text) {
    var reader = new Reader(text);
    for (var at = 0; at < text.length(); at++) {
      reader.read(at);
    }
    reader.endWord();
    return new PlainWords(List.copyOf(reader.words), List.copyOf(reader.starts));
  }

  int size() {
    return words.size();
  }

  String word(int at) {
    return words.get(at);
  }

  int start(int at) {
    return starts.get(at);
  }

  /** {@code c} in lower case without its accent; typographic apostrophes and hyphens as ASCII. */
  private static char plain(char c) {
    if (c < 128) {
      return Character.toLowerCase(c);
    }
    return switch (c) {
      case '’', '‘' -> '\'';
      case '‐', '‑' -> '-';
      default ->
          Character.toLowerCase(
              Normalizer.normalize(String.valueOf(c), Normalizer.Form.NFD).charAt(0));
    };
  }

  /** Reads a sentence character by character, one word at a time. */
  private static final class Reader {
    private final String text;
    private final List<String> words = new ArrayList<>();
    private final List<Integer> starts = new ArrayList<>();
    private final StringBuilder word = new StringBuilder();
    private int start;

    Reader(String text) {
      this.text = text;
    }

    void read(int at) {
      var c = text.charAt(at);
      if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
        endWord();
      } else if (c == '—' || c == '–') {
        endWord();
        add(DASH, at);
      } else if (partsClauses(c, at)) {
        endWord();
        add(String.valueOf(c), at);
      } else if (DROPPED.indexOf(c) < 0 && Character.getType(c) != Character.NON_SPACING_MARK) {
        if (word.isEmpty()) {
          start = at;
        }
        word.append(plain(c));
      }
    }

    /**
     * Whether the {@code c} at {@code at} is punctuation of the sentence rather than part of a word
     * such as "1,000", "10:30" or "send()".
     */
    private boolean partsClauses(char c, int at) {
      return switch (c) {
        case ',', ':' -> word.isEmpty() || at + 1 == text.length() || !joinsNext(at + 1);
        case ';' -> true;
        case '(' -> word.isEmpty();
        case ')' -> word.indexOf("(") < 0;
        default -> false;
      };
    }

    private boolean joinsNext(int next) {
      return Character.isLetterOrDigit(text.charAt(next));
    }

    /** Ends the word being read, without the period and the quotes around it. */
    void endWord() {
      var from = 0;
      var to = word.length();
      while (from < to && "'_".indexOf(word.charAt(from)) >= 0) {
        from++;
      }
      while (from < to && "._".indexOf(word.charAt(to - 1)) >= 0) {
        to--;
      }
      var read = word.substring(from, to);
      word.setLength(0);
      if (read.equals("-") || read.equals("--")) {
        add(DASH, start);
      } else if (read.equals("can't")) {
        add("cannot", start);
      } else if (read.endsWith("n't")) {
        add(read.substring(0, read.length() - "n't".length()), start);
        add("not", start);
      } else if (!read.isEmpty()) {
        var reference = REFERENCE.matcher(read);
        add(reference.matches() ? reference.replaceFirst("#$1") : read, start);
      }
    }

    private void add(String read, int at) {
      words.add(read);
      starts.add(at);
    }
  }
}
