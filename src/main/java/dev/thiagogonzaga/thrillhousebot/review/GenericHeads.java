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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A closed list of generic heads: a determiner and noun ({@code phrases}), with an optional word
 * before them ({@code leaders}, "all the features") and an optional relative pronoun after them
 * ({@code relatives}, "the features that"). A partitive before them ({@code partitives}, "none of",
 * "two of", "the majority of the features") may select a part and claims nothing whole, unless its
 * quantifier covers the whole list ({@link #WHOLE_LIST_QUANTIFIERS}: "all of", "each of", "the rest
 * of"). One of {@code softeners} right before that quantifier or before a leader makes it partial
 * too ("nearly all of", "almost all the features", "quase todos os recursos").
 */
record GenericHeads(
    Set<String> phrases,
    Set<String> leaders,
    Set<String> partitives,
    Set<String> relatives,
    Set<String> softeners) {

  /**
   * The quantifiers of an English partitive that cover the whole list ("all of", "each of", "the
   * rest of"), after which a generic head is still the claim. Any other partitive ("none of", "two
   * of", "the majority of", "a list of") may select part of it, so the sentence stays.
   */
  private static final Set<String> WHOLE_LIST_QUANTIFIERS =
      Set.of(
          "all",
          "each",
          "both",
          "each one",
          "every one",
          "every single one",
          "the rest",
          "the whole",
          "the entire set");

  /**
   * How many words the generic heads read at most: the longest whole-list quantifier, "of", the
   * determiner and noun, and a relative pronoun ("every single one of the features that").
   */
  private static final int TAIL_WINDOW =
      WHOLE_LIST_QUANTIFIERS.stream().mapToInt(q -> q.split(" ").length).max().orElse(1) + 4;

  /** A word, as the generic heads are read: letters, digits and the joiners a name may hold. */
  static final Pattern TAIL_WORD = Pattern.compile("[\\p{L}\\p{N}_'’-]++");

  /**
   * The last word before a quantifier or leader, without the emphasis markup that may stand right
   * around it ("**almost** "). An underscore inside a name is no markup ("is_almost").
   */
  private static final Pattern LAST_WORD =
      Pattern.compile(
          "(?<![\\p{L}\\p{N}_'’-])[*_]{0,3}+([\\p{L}\\p{N}'’-]++)[*_]{0,3}+[\\s\\p{Z}]++\\z");

  /**
   * Where the generic head that ends {@code text} starts, its leader included; {@code -1} when the
   * text does not end with one. Only the last words, separated by spaces alone, are read.
   */
  int startAtEnd(String text) {
    var words = tailWords(text);
    var n = words.size();
    if (n > 0 && relatives.contains(word(text, words.get(n - 1)))) {
      n--;
    }
    if (n < 2
        || !phrases.contains(word(text, words.get(n - 2)) + " " + word(text, words.get(n - 1)))) {
      return -1;
    }
    if (n > 2 && partitives.contains(word(text, words.get(n - 3)))) {
      return n > 3 && wholeList(text, words, n - 4) ? words.get(n - 4)[0] : -1;
    }
    if (n > 2 && leaders.contains(word(text, words.get(n - 3)))) {
      var leader = words.get(n - 3)[0];
      return softened(text, leader) ? -1 : leader;
    }
    return words.get(n - 2)[0];
  }

  /**
   * Whether the word right before {@code start}, read from the whole text and not only the words
   * the window holds, is one of {@link #softeners}, emphasis markup around it or not.
   */
  private boolean softened(String text, int start) {
    var last = LAST_WORD.matcher(text).region(0, start);
    return last.find() && softeners.contains(last.group(1).toLowerCase(Locale.ROOT));
  }

  /**
   * Whether the quantifier ending at {@code at} covers the whole list: one of {@link
   * #WHOLE_LIST_QUANTIFIERS} of up to three words, not after one of {@link #softeners} ("nearly
   * all", "almost each", "almost every single one").
   */
  private boolean wholeList(String text, List<int[]> words, int at) {
    var phrase = "";
    for (int from = at; from >= Math.max(0, at - 2); from--) {
      var next = word(text, words.get(from));
      phrase = phrase.isEmpty() ? next : next + " " + phrase;
      if (WHOLE_LIST_QUANTIFIERS.contains(phrase)) {
        return !softened(text, words.get(from)[0]);
      }
    }
    return false;
  }

  static String word(String text, int[] span) {
    return text.substring(span[0], span[1]).toLowerCase(Locale.ROOT);
  }

  /**
   * The spans of the last {@link #TAIL_WINDOW} words of {@code text} that only spaces separate from
   * each other and from its end; none when anything else follows the last word.
   */
  static List<int[]> tailWords(String text) {
    var spans = new ArrayList<int[]>();
    var words = TAIL_WORD.matcher(text);
    while (words.find()) {
      if (spans.size() == TAIL_WINDOW) {
        spans.removeFirst();
      }
      spans.add(new int[] {words.start(), words.end()});
    }
    if (spans.isEmpty()
        || !PurposeConformity.isUnicodeWhitespaceOnly(text.substring(spans.getLast()[1]))) {
      return List.of();
    }
    var first = spans.size() - 1;
    while (first > 0
        && PurposeConformity.isUnicodeWhitespaceOnly(
            text.substring(spans.get(first - 1)[1], spans.get(first)[0]))) {
      first--;
    }
    return spans.subList(first, spans.size());
  }
}
