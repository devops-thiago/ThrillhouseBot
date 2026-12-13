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

import dev.thiagogonzaga.thrillhousebot.review.ai.SentenceBreaks;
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
 * in a canonical form ({@link #canonical}) that leaves those out and keeps every word and digit. A
 * text names the one criterion whose canonical form is its own. When none is, or several are, the
 * word rule the section had before decides ({@link #byWords}), but only when it picks one
 * criterion, the text holds every number of that criterion, and the two agree in negation: a
 * verdict on "HTTP 400" never answers a criterion on "HTTP 413", nor one on "can" a criterion on
 * "cannot". Otherwise the text is about no criterion.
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

  /**
   * A blank of any kind: every character Unicode counts as white space, the no-break and the
   * ideographic ones included, which {@code \s} leaves out.
   */
  private static final Pattern BLANKS = Pattern.compile("\\p{IsWhite_Space}++");

  /**
   * A mark opening a text in canonical form, with the blank after it: a list mark ("-", "+", "1.",
   * "1)"), a task mark ("[ ]", "[x]"), or a number in brackets ("(1)"). An issue reference ("#12 is
   * fixed") and a number before a colon ("404: returned when …") are what the criterion says, not a
   * mark. {@link #LEADING_LABEL} is tried after it.
   */
  private static final Pattern LEADING_MARK =
      Pattern.compile("(?:[-+]|\\[[ x]]|\\d{1,4}[.)]|\\(\\d{1,4}\\))(?: |$)");

  /**
   * A number given to the criterion opening a text in canonical form, with the blank after it:
   * "ac1:", "ac-1:", "criterion 1 -".
   */
  private static final Pattern LEADING_LABEL =
      Pattern.compile("(?:ac[ -]?|criterion )\\d{1,4} ?[-.):](?: |$)");

  /**
   * A run of emphasis or code marks where it is one: at the edge of a word. Between two letters or
   * digits the same character is part of what is written ("2*3", "max_codes", "a~b").
   */
  private static final Pattern MARKS =
      Pattern.compile("(?<![\\p{L}\\p{N}])[*~`_]++|[*~`_]++(?![\\p{L}\\p{N}])");

  /** A number: digits, with the separators and the decimal mark written inside it. */
  private static final Pattern NUMBER = Pattern.compile("\\d++(?:[.,]\\d++)*+");

  /** A separator of thousands inside a number: three digits follow it, and no fourth. */
  private static final Pattern THOUSANDS = Pattern.compile("[.,](?=\\d{3}(?!\\d))");

  /** What may close a sentence, dropped from the end of a text. */
  private static final String SENTENCE_END = ".!?;:,";

  /** What may end the criterion a gap states, besides a dash. */
  private static final List<String> GAP_SEPARATORS = List.of(": ", ", but ");

  /**
   * What ends a clause inside a criterion, followed by a blank: "; ", ": ", ", ", ". ". A period
   * that closes an {@link #ABBREVIATION} ends none.
   */
  private static final String CLAUSE_BREAKS = ";:,.";

  /**
   * An abbreviation or a title a period closes ("e.g.", "etc.", "Dr."), read on the canonical form,
   * where case is gone: {@link SentenceBreaks#ABBREVIATION} without its case.
   */
  private static final Pattern ABBREVIATION =
      Pattern.compile(SentenceBreaks.ABBREVIATION.pattern(), Pattern.CASE_INSENSITIVE);

  /**
   * {@code text} as it is compared: blanks folded, emphasis and code marks at the edges of words
   * removed ({@code *}, {@code ~}, backticks, underscores), typographic quotes and dashes written
   * plainly, case folded, and the marks or label before it, the quotes around it and the
   * punctuation closing it dropped. Every word and digit stays, and so does a mark written inside a
   * word or a number. Only the first {@value #MAX_TEXT_CHARS} characters are read.
   */
  static String canonical(String text) {
    var plain =
        BLANKS
            .matcher(read(text))
            .replaceAll(" ")
            .replace('“', '"')
            .replace('”', '"')
            .replace('„', '"')
            .replace('‘', '\'')
            .replace('’', '\'')
            .replace('—', '-')
            .replace('–', '-')
            .replace('‑', '-')
            .replace('−', '-')
            .replace("…", "...");
    plain = MARKS.matcher(plain).replaceAll("");
    return unwrapped(BLANKS.matcher(plain).replaceAll(" ").toLowerCase(Locale.ROOT));
  }

  /** The part of {@code text} that is read: its first {@value #MAX_TEXT_CHARS} characters. */
  private static String read(String text) {
    var given = text == null ? "" : text;
    return given.length() > MAX_TEXT_CHARS ? given.substring(0, MAX_TEXT_CHARS) : given;
  }

  /**
   * Where {@code text} goes on after the mark or label ({@link #LEADING_MARK}, else {@link
   * #LEADING_LABEL}) that opens its region from {@code start} to {@code end}; {@code start} when
   * none does.
   */
  private static int afterLeadingMark(String text, int start, int end) {
    for (var opening : List.of(LEADING_MARK, LEADING_LABEL)) {
      var mark = opening.matcher(text).region(start, end);
      if (mark.lookingAt()) {
        return mark.end();
      }
    }
    return start;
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
      start = afterLeadingMark(text, start, end);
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
   * The numbers {@code text} holds, each once. A point or a comma followed by exactly three digits
   * separates thousands, whichever mark it is, so "2,000,000", "2.000.000" and "2000000" are one
   * number, and a criterion's "1.500" is a verdict's "1,500". A decimal with three digits after the
   * point is read the same way ("5.100" is "5100"): the notation cannot tell the two apart, and a
   * model copying a criterion changes its separators far more often than a criterion turns on such
   * a decimal. Any other decimal is read as written ("5.1" is not "1.5", nor "5.10").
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
    var text = read(stated);
    var same = sameForm(canonical(text), criteria);
    if (same.size() == 1) {
      return same.getFirst();
    }
    var written = MarkdownSafe.oneLine(text);
    var exact =
        same.stream().filter(at -> MarkdownSafe.oneLine(criteria.get(at)).equals(written)).toList();
    if (exact.size() == 1) {
      return exact.getFirst();
    }
    var at = byWords(text, criteria);
    return at >= 0 && numbers(text).containsAll(numbers(criteria.get(at))) ? at : -1;
  }

  /**
   * The position of the criterion a verdict that names none ({@link #ofVerdict}) restates, or -1:
   * the one the word rule picks, when the verdict leaves a number of the criterion out and holds
   * none the criterion lacks. Such a verdict can record its criterion unmet for the commit under
   * review ({@link LinkedIssueRecords#ofRound}); it never counts as met.
   */
  static int inOtherWords(String stated, List<String> criteria) {
    if (ofVerdict(stated, criteria) >= 0) {
      return -1;
    }
    var text = read(stated);
    var at = byWords(text, criteria);
    return at >= 0 && numbers(criteria.get(at)).containsAll(numbers(text)) ? at : -1;
  }

  /**
   * The one criterion {@code text} shares half the words of and more than of any other ({@link
   * LinkedIssueCriteria#sharedHalf}), when the two agree in negation, or -1. The word rule counts
   * words, not what is said of them: "admins can delete shifts" shares every word with "admins
   * cannot delete shifts".
   */
  private static int byWords(String text, List<String> criteria) {
    var at = LinkedIssueCriteria.sharedHalf(text, criteria);
    return at >= 0
            && SummarySurfaceDeduplicator.claim(text).negated()
                == SummarySurfaceDeduplicator.claim(criteria.get(at)).negated()
        ? at
        : -1;
  }

  /**
   * The position in {@code criteria} of the criterion a gap states, given what the gap says after
   * {@code Linked issue #N:}, or -1. The gap opens with the whole of one criterion and a dash, the
   * longest such one; or what stands before its first dash, colon or ", but" names a criterion as a
   * verdict does ({@link #ofVerdict}); or what stands before its dash is the opening of exactly one
   * criterion, at least {@value #MIN_PREFIX_WORDS} words of it and ending between two words or at a
   * clause break ({@link #opening}), as the summary prompt's "criterion, shortened" is.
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

  /**
   * The position of the criterion a gap that does not open with {@code Linked issue #N:} states by
   * quoting it, given the passages it quotes, or -1: each passage is the whole of one criterion in
   * canonical form, and every one of them is the same criterion. A gap quoting only part of a
   * criterion, even its first clause, may report another defect of the same feature ("'Staff can
   * snooze a reminder for 1 to 14 days' but the snooze fires a day early"); one quoting anything
   * else as well, or nothing, makes a claim of its own (#1770).
   */
  static int ofQuotes(List<String> passages, List<String> criteria) {
    var named = -1;
    for (var passage : passages) {
      var same = sameForm(canonical(passage), criteria);
      if (same.size() != 1 || (named >= 0 && named != same.getFirst())) {
        return -1;
      }
      named = same.getFirst();
    }
    return named;
  }

  /**
   * The one criterion that {@code form}, a few words long at least, is the opening words of: the
   * criterion goes on after them with a blank, or with a clause break and a blank ("for 1 to 14
   * days; snooze requests …", #1770). A mark with no blank after it is inside a number ("1.5",
   * "1,500"), and a period closing an abbreviation or a title ("e.g. ", "Dr. ") is inside a
   * sentence; a form ending before either opens no criterion.
   */
  private static int opening(String form, List<String> criteria) {
    if (form.split(" ").length < MIN_PREFIX_WORDS) {
      return -1;
    }
    var opened = new ArrayList<Integer>();
    for (var at = 0; at < criteria.size(); at++) {
      if (opens(form, canonical(criteria.get(at)))) {
        opened.add(at);
      }
    }
    return opened.size() == 1 ? opened.getFirst() : -1;
  }

  /** Whether {@code criterion} goes on after {@code form} with a blank or a clause break. */
  private static boolean opens(String form, String criterion) {
    if (criterion.startsWith(form + " ")) {
      return true;
    }
    var next = form.length();
    return criterion.startsWith(form)
        && criterion.startsWith(" ", next + 1)
        && CLAUSE_BREAKS.indexOf(criterion.charAt(next)) >= 0
        && !closesAnAbbreviation(criterion, next);
  }

  /** Whether the mark at {@code at} in {@code criterion} is a period closing an abbreviation. */
  private static boolean closesAnAbbreviation(String criterion, int at) {
    var lead = criterion.substring(Math.max(0, at - SentenceBreaks.ABBREVIATION_CHARS), at + 1);
    return criterion.charAt(at) == '.' && ABBREVIATION.matcher(lead).find();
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
