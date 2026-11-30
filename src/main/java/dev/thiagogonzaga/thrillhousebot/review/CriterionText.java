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
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Which acceptance criterion of an issue a text speaks about: a review call's verdict, which copies
 * the criterion, or a gap of the summary call, which the prompt asks to shorten it. Every decision
 * about a criterion asks here, so storing a record, clearing it and listing a gap beside it cannot
 * disagree.
 *
 * <p>A model rarely copies a criterion byte for byte: it keeps the list or task mark, drops the
 * full stop, straightens the quotes, takes the emphasis out. Texts are compared in a canonical form
 * ({@link #canonical}) that leaves those out and keeps every word, digit and other character. A
 * text names the one criterion whose canonical form is its own. When none is, or two are, the rule
 * the section had before decides, but only when it picks one criterion and the two texts hold the
 * same numbers, so a verdict on "HTTP 400" never answers a criterion on "HTTP 413". Otherwise the
 * text is about no criterion: nothing is stored or cleared for it.
 */
final class CriterionText {

  private CriterionText() {}

  /** Words a shortened criterion needs before it is read as the opening of one. */
  static final int MIN_PREFIX_WORDS = 4;

  /** A blank of any kind, the no-break ones included, which {@code \s} leaves out. */
  private static final Pattern BLANKS = Pattern.compile("[\\s\\u00A0\\u2007\\u202F]++");

  /** A list mark or a task mark opening the text: "- ", "* ", "+ ", "1. ", "[ ] ", "[x] ". */
  private static final Pattern LEADING_MARK =
      Pattern.compile("^(?:[-*+]|\\d{1,9}[.)]|\\[[ xX]])(?: |$)");

  /** An underscore run that is emphasis: at the edge of a word, not inside a name. */
  private static final Pattern EMPHASIS_UNDERSCORES =
      Pattern.compile("(?<![\\p{L}\\p{N}])_++|_++(?![\\p{L}\\p{N}])");

  /** A run of digits. */
  private static final Pattern NUMBER = Pattern.compile("\\d++");

  /** What may close a sentence, dropped from the end of a text. */
  private static final String SENTENCE_END = ".!?;:,";

  /** The entities a rendered line may hold for a character the issue wrote. */
  private static final List<String[]> ENTITIES =
      List.of(
          new String[] {"&lt;", "<"},
          new String[] {"&gt;", ">"},
          new String[] {"&#96;", "`"},
          new String[] {"&quot;", "\""},
          new String[] {"&#39;", "'"},
          new String[] {"&amp;", "&"});

  /**
   * {@code text} as it is compared: blanks folded, list and task marks taken off the front,
   * emphasis and code marks removed ({@code *}, {@code ~}, backticks, underscores around a word),
   * typographic quotes and dashes written plainly, the common entities read as their character,
   * case folded, and the quotes around the whole and the punctuation closing it dropped. Digits,
   * and every other character, stay.
   */
  static String canonical(String text) {
    var plain = BLANKS.matcher(text == null ? "" : text).replaceAll(" ").strip();
    for (var entity : ENTITIES) {
      plain = plain.replace(entity[0], entity[1]);
    }
    plain =
        plain
            .replace('“', '"')
            .replace('”', '"')
            .replace('„', '"')
            .replace('‘', '\'')
            .replace('’', '\'')
            .replace('—', '-')
            .replace('–', '-')
            .replace('‑', '-')
            .replace('−', '-')
            .replace("…", "...")
            .replace("*", "")
            .replace("~", "")
            .replace("`", "");
    plain = EMPHASIS_UNDERSCORES.matcher(plain).replaceAll("");
    return unwrapped(BLANKS.matcher(plain).replaceAll(" ").strip().toLowerCase(Locale.ROOT));
  }

  /** {@code text} without its leading marks, the quotes around it and its closing punctuation. */
  private static String unwrapped(String text) {
    var current = text;
    var settled = false;
    while (!settled) {
      var next = LEADING_MARK.matcher(current).replaceFirst("").strip();
      while (!next.isEmpty() && SENTENCE_END.indexOf(next.charAt(next.length() - 1)) >= 0) {
        next = next.substring(0, next.length() - 1).strip();
      }
      if (next.length() > 1
          && (next.charAt(0) == '"' || next.charAt(0) == '\'')
          && next.charAt(next.length() - 1) == next.charAt(0)) {
        next = next.substring(1, next.length() - 1).strip();
      }
      settled = next.equals(current);
      current = next;
    }
    return current;
  }

  /** The numbers {@code text} holds, each once. */
  static Set<String> numbers(String text) {
    var numbers = new TreeSet<String>();
    var number = NUMBER.matcher(canonical(text));
    while (number.find()) {
      numbers.add(number.group());
    }
    return numbers;
  }

  /**
   * The position in {@code criteria} of the criterion a verdict on {@code stated} judges, or -1:
   * the one criterion whose canonical form is {@code stated}'s; with none or several, the one the
   * word rule picks ({@link LinkedIssueCriteria#sharedHalf}) when it holds the same numbers.
   */
  static int ofVerdict(String stated, List<String> criteria) {
    var same = sameForm(canonical(stated), criteria);
    if (same.size() == 1) {
      return same.getFirst();
    }
    // Criteria that differ by case or marks alone have one canonical form: the text as written
    // tells them apart when it is one of them character for character.
    var written = MarkdownSafe.oneLine(stated);
    var exact =
        same.stream().filter(at -> MarkdownSafe.oneLine(criteria.get(at)).equals(written)).toList();
    if (exact.size() == 1) {
      return exact.getFirst();
    }
    var byWords = LinkedIssueCriteria.sharedHalf(stated, criteria);
    return byWords >= 0 && numbers(stated).equals(numbers(criteria.get(byWords))) ? byWords : -1;
  }

  /**
   * The position of the criterion a verdict that judges none ({@link #ofVerdict}) still speaks of
   * in other words, or -1: the one the word rule picks, when the verdict holds no number the
   * criterion lacks. Such a verdict stores no record and clears none; it only gets the line a
   * verdict got before records were kept, for the round it is given in.
   */
  static int inOtherWords(String stated, List<String> criteria) {
    if (ofVerdict(stated, criteria) >= 0) {
      return -1;
    }
    var byWords = LinkedIssueCriteria.sharedHalf(stated, criteria);
    return byWords >= 0 && numbers(criteria.get(byWords)).containsAll(numbers(stated))
        ? byWords
        : -1;
  }

  /**
   * The position in {@code criteria} of the criterion a gap states, given what the gap says after
   * {@code Linked issue #N:}, or -1. The gap names a criterion as a verdict does ({@link
   * #ofVerdict}), by what stands before its first dash; or it opens with the whole criterion, dash
   * and all, the longest such one; or what stands before its dash is the opening of exactly one
   * criterion, at least {@value #MIN_PREFIX_WORDS} words of it, as the summary prompt's "criterion,
   * shortened" is.
   */
  static int ofGap(String afterTheColon, List<String> criteria) {
    var whole = canonical(afterTheColon);
    var longest = -1;
    for (var at = 0; at < criteria.size(); at++) {
      var form = canonical(criteria.get(at));
      if (whole.startsWith(form + " - ")
          && (longest < 0 || form.length() > canonical(criteria.get(longest)).length())) {
        longest = at;
      }
    }
    if (longest >= 0) {
      return longest;
    }
    var stated = DescriptionGapCarryover.criterionOf(afterTheColon);
    var named = ofVerdict(stated, criteria);
    return named >= 0 ? named : opening(canonical(stated), criteria);
  }

  /** The one criterion that {@code form}, a few words long at least, is the opening words of. */
  private static int opening(String form, List<String> criteria) {
    if (form.split(" ").length < MIN_PREFIX_WORDS) {
      return -1;
    }
    var opened = new ArrayList<Integer>();
    for (var at = 0; at < criteria.size(); at++) {
      if (canonical(criteria.get(at)).startsWith(form + " ")) {
        opened.add(at);
      }
    }
    return opened.size() == 1 ? opened.getFirst() : -1;
  }

  /** The positions of the criteria whose canonical form is {@code form}. */
  private static List<Integer> sameForm(String form, List<String> criteria) {
    var same = new ArrayList<Integer>();
    for (var at = 0; at < criteria.size(); at++) {
      if (!form.isEmpty() && canonical(criteria.get(at)).equals(form)) {
        same.add(at);
      }
    }
    return same;
  }
}
