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
 * <p>A model rarely copies a criterion byte for byte: it keeps the list or task mark, numbers it
 * ("AC1:"), drops the full stop, straightens the quotes, takes the emphasis out. Texts are compared
 * in a canonical form ({@link #canonical}) that leaves those out and keeps every word, digit and
 * other character. A text names the one criterion whose canonical form is its own. When none is, or
 * several are, the word rule the section had before decides ({@link #byWords}), but only when it
 * picks one criterion, the text holds every number of that criterion, and the two agree in negation
 * outside an aside in parentheses: a verdict on "HTTP 400" never answers a criterion on "HTTP 413",
 * nor one on "can" a criterion on "cannot". Otherwise the text is about no criterion.
 */
final class CriterionText {

  private CriterionText() {}

  /** Words a shortened criterion needs before it is read as the opening of one. */
  static final int MIN_PREFIX_WORDS = 4;

  /**
   * Characters of a text that are read. The section clips a criterion well below this, so a text
   * that names one fits; a longer one is read up to here, which bounds the work on a model's text.
   */
  static final int MAX_TEXT_CHARS = 400;

  /** A blank of any kind, the no-break ones included, which {@code \s} leaves out. */
  private static final Pattern BLANKS = Pattern.compile("[\\s\\u00A0\\u2007\\u202F]++");

  /**
   * A mark or a label opening a text in canonical form, with the blank after it: a list mark ("-",
   * "+", "1.", "1)"), a task mark ("[ ]", "[x]"), or a number given to the criterion ("ac1:",
   * "criterion 1 -", "(1)", "#1", "1:").
   */
  private static final Pattern LEADING_MARK =
      Pattern.compile(
          "(?:[-+]|\\[[ x]]|\\d{1,4}[.):]|\\(\\d{1,4}\\)|#\\d{1,4}"
              + "|ac ?\\d{1,4}[.):]?|criterion \\d{1,4} ?[-.):]?)(?: |$)");

  /** An underscore run that is emphasis: at the edge of a word, not inside a name. */
  private static final Pattern EMPHASIS_UNDERSCORES =
      Pattern.compile("(?<![\\p{L}\\p{N}])_++|_++(?![\\p{L}\\p{N}])");

  /** A number: digits, with the separators and the decimal mark written inside it. */
  private static final Pattern NUMBER = Pattern.compile("\\d++(?:[.,]\\d++)*+");

  /** A separator of thousands inside a number: three digits follow it, and no fourth. */
  private static final Pattern THOUSANDS = Pattern.compile("[.,](?=\\d{3}(?!\\d))");

  /** An aside in parentheses, which says nothing of the criterion's own polarity. */
  private static final Pattern ASIDE = Pattern.compile("\\([^()]{0,200}+\\)");

  /** What may close a sentence, dropped from the end of a text. */
  private static final String SENTENCE_END = ".!?;:,";

  /** What may end the criterion a gap states, besides a dash. */
  private static final List<String> GAP_SEPARATORS = List.of(": ", ", but ");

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
   * {@code text} as it is compared: blanks folded, emphasis and code marks removed ({@code *},
   * {@code ~}, backticks, underscores around a word), typographic quotes and dashes written
   * plainly, full-width digits as digits, the common entities read as their character, case folded,
   * and the marks or label before it, the quotes around it and the punctuation closing it dropped.
   * Digits, and every other character, stay. Only the first {@value #MAX_TEXT_CHARS} characters are
   * read.
   */
  static String canonical(String text) {
    var read = text == null ? "" : text;
    var plain =
        BLANKS
            .matcher(read.length() > MAX_TEXT_CHARS ? read.substring(0, MAX_TEXT_CHARS) : read)
            .replaceAll(" ");
    for (var entity : ENTITIES) {
      plain = plain.replace(entity[0], entity[1]);
    }
    var written = new StringBuilder(plain.length());
    for (var i = 0; i < plain.length(); i++) {
      written.append(plainly(plain.charAt(i)));
    }
    plain = EMPHASIS_UNDERSCORES.matcher(written).replaceAll("");
    return unwrapped(BLANKS.matcher(plain).replaceAll(" ").toLowerCase(Locale.ROOT));
  }

  /** {@code c} as it is compared: {@code ""} for a mark that is left out. */
  private static String plainly(char c) {
    return switch (c) {
      case '“', '”', '„' -> "\"";
      case '‘', '’' -> "'";
      case '—', '–', '‑', '−' -> "-";
      case '…' -> "...";
      case '*', '~', '`' -> "";
      default -> c >= '０' && c <= '９' ? String.valueOf((char) (c - '０' + '0')) : String.valueOf(c);
    };
  }

  /**
   * {@code text} without the marks before it, the quotes around it and the punctuation closing it.
   * Both ends only ever move inwards, so the text is walked once however many marks it opens with.
   */
  private static String unwrapped(String text) {
    var start = 0;
    var end = text.length();
    var settled = false;
    while (!settled) {
      var from = start;
      var to = end;
      while (start < end && text.charAt(start) == ' ') {
        start++;
      }
      var mark = LEADING_MARK.matcher(text).region(start, end);
      if (mark.lookingAt()) {
        start = mark.end();
      }
      while (end > start && (" " + SENTENCE_END).indexOf(text.charAt(end - 1)) >= 0) {
        end--;
      }
      if (end - start > 1
          && (text.charAt(start) == '"' || text.charAt(start) == '\'')
          && text.charAt(end - 1) == text.charAt(start)) {
        start++;
        end--;
      }
      settled = from == start && to == end;
    }
    return text.substring(start, end);
  }

  /**
   * The numbers {@code text} holds, each once: thousands written with or without separators are one
   * number ("2,000,000" is "2000000"); a decimal is read as written ("5.1" is not "1.5").
   */
  static Set<String> numbers(String text) {
    var numbers = new TreeSet<String>();
    var number = NUMBER.matcher(canonical(text));
    while (number.find()) {
      numbers.add(THOUSANDS.matcher(number.group()).replaceAll(""));
    }
    return numbers;
  }

  /**
   * The position in {@code criteria} of the criterion a verdict on {@code stated} judges, or -1:
   * the one criterion whose canonical form is {@code stated}'s; of several with that form, the one
   * written as {@code stated} is, character for character; with neither, the one the word rule
   * picks ({@link #byWords}) when {@code stated} holds every number it holds.
   */
  static int ofVerdict(String stated, List<String> criteria) {
    var same = sameForm(canonical(stated), criteria);
    if (same.size() == 1) {
      return same.getFirst();
    }
    var written = MarkdownSafe.oneLine(stated);
    var exact =
        same.stream().filter(at -> MarkdownSafe.oneLine(criteria.get(at)).equals(written)).toList();
    if (exact.size() == 1) {
      return exact.getFirst();
    }
    var at = byWords(stated, criteria);
    return at >= 0 && numbers(stated).containsAll(numbers(criteria.get(at))) ? at : -1;
  }

  /**
   * The position of the criterion a verdict that judges none ({@link #ofVerdict}) still speaks of
   * in other words, or -1: the one the word rule picks, when the verdict leaves a number of the
   * criterion out and holds none the criterion lacks. Such a verdict stores no record and clears
   * none; it only gets the line a verdict always got, for the round it is given in.
   */
  static int inOtherWords(String stated, List<String> criteria) {
    if (ofVerdict(stated, criteria) >= 0) {
      return -1;
    }
    var at = byWords(stated, criteria);
    return at >= 0 && numbers(criteria.get(at)).containsAll(numbers(stated)) ? at : -1;
  }

  /**
   * The one criterion {@code stated} shares half the words of and more than of any other ({@link
   * LinkedIssueCriteria#sharedHalf}), when the two agree in negation, or -1. The word rule counts
   * words, not what is said of them: "admins can delete shifts" shares every word with "admins
   * cannot delete shifts".
   */
  private static int byWords(String stated, List<String> criteria) {
    var read = stated == null ? "" : stated;
    var text = read.length() > MAX_TEXT_CHARS ? read.substring(0, MAX_TEXT_CHARS) : read;
    var at = LinkedIssueCriteria.sharedHalf(text, criteria);
    return at >= 0 && negates(text) == negates(criteria.get(at)) ? at : -1;
  }

  /** Whether {@code text} negates what it says, an aside in parentheses left out: "(not 500)". */
  private static boolean negates(String text) {
    return SummarySurfaceDeduplicator.claim(ASIDE.matcher(text).replaceAll(" ")).negated();
  }

  /**
   * The position in {@code criteria} of the criterion a gap states, given what the gap says after
   * {@code Linked issue #N:}, or -1. The gap opens with the whole of one criterion and a dash, the
   * longest such one; or what stands before its first dash, colon or ", but" names a criterion as a
   * verdict does ({@link #ofVerdict}); or what stands before its dash is the opening of exactly one
   * criterion, at least {@value #MIN_PREFIX_WORDS} words of it, as the summary prompt's "criterion,
   * shortened" is.
   */
  static int ofGap(String afterTheColon, List<String> criteria) {
    var whole = canonical(afterTheColon);
    var opened =
        criteria.stream()
            .map(CriterionText::canonical)
            .filter(form -> whole.startsWith(form + " - "))
            .mapToInt(String::length)
            .max();
    if (opened.isPresent()) {
      var longest = sameForm(whole.substring(0, opened.getAsInt()), criteria);
      if (longest.size() == 1) {
        return longest.getFirst();
      }
    }
    var beforeTheDash = DescriptionGapCarryover.criterionOf(afterTheColon);
    var stated = new ArrayList<String>(List.of(beforeTheDash));
    for (var separator : GAP_SEPARATORS) {
      var at = afterTheColon.indexOf(separator);
      if (at > 0) {
        stated.add(afterTheColon.substring(0, at));
      }
    }
    for (var candidate : stated) {
      var named = ofVerdict(candidate, criteria);
      if (named >= 0) {
        return named;
      }
    }
    return opening(canonical(beforeTheDash), criteria);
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
