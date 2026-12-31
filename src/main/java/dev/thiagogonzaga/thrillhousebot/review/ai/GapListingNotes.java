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
package dev.thiagogonzaga.thrillhousebot.review.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Removes what a description gap says about its own listing (#1772): "(already listed, not repeated
 * here)", "(already reported as G-labeled review feedback …)", "… and stays open". The summary call
 * is shown the gaps an earlier round listed and writes such a note to say how it handled one; the
 * bullet then carries it to a reader who never saw the prompt, round after round.
 *
 * <p>Only a parenthetical and a closing "and stays open" are read. Anywhere else the same words may
 * be the one reason the gap gives: "says the dependency is added here; it was already listed". A
 * parenthetical is read part by part between commas, semicolons and spaced dashes, and only a part
 * that is such a note goes. A phrase that may as well be about the code stays: "already reported by
 * the gateway" names no review, and "a reminder stays open until snoozed" is no claim's status.
 * Nothing inside a code span or double quotes is read, since a gap quotes the description there.
 */
final class GapListingNotes {

  private GapListingNotes() {}

  /** A character no pattern here matches, standing in for each one quoted. */
  private static final char QUOTED = '\uFFFC';

  /** Text between double quotes, straight or curly, on one line. */
  private static final Pattern QUOTE = Pattern.compile("\"[^\"\\n]*+\"|“[^“”\\n]*+”");

  /** Stands in for each character of a parenthetical inside the one being read. */
  private static final char NESTED = '\uFFFB';

  /** A parenthetical that holds no other; group 1 is its content. */
  private static final Pattern PARENTHETICAL = Pattern.compile("\\(([^()\\n]*+)\\)");

  /** What divides a parenthetical into parts: a comma, a semicolon or a spaced dash. */
  private static final Pattern SEPARATOR = Pattern.compile("[,;]|(?<=\\s)[—–-](?=\\s)");

  /** The words a note may open with: "but re-affirmed here", "it was already listed". */
  private static final Pattern OPENING =
      Pattern.compile("(?i)^(?:(?:it|this|is|was|so|and|but)\\s)*+");

  /**
   * A part that is only a note. "already reported" and "not repeated again" alone may be what the
   * code does, and stay.
   */
  private static final List<Pattern> NOTES =
      List.of(
          Pattern.compile(
              "(?i)already\\s(?:been\\s)?listed(?:\\s(?:here|above|below|elsewhere|separately))?"),
          Pattern.compile(
              "(?i)already\\s(?:been\\s)?(?:reported|flagged|raised|noted|mentioned)"
                  + "\\s(?:here|above|below|elsewhere|separately)"),
          Pattern.compile(
              "(?i)not\\s(?:repeated|re-?listed|duplicated|restated)\\s(?:here|above|below)"),
          Pattern.compile("(?i)(?:re-?affirmed|re-?stated|repeated)\\shere"));

  /** A part that is a note when it also holds one of the {@link #REVIEW_WORDS}. */
  private static final List<Pattern> NOTES_ON_A_REVIEW =
      List.of(
          Pattern.compile(
              "(?i)already\\s(?:been\\s)?(?:listed|reported|flagged|raised|noted|mentioned)"
                  + "\\s(?:as|per|in|by|under|from|with)\\s.*"),
          Pattern.compile("(?i)re-?affirmed\\shere\\s(?:per|as|from|by)\\s.*"));

  /** The review's own words: with one of them, "already reported as …" is about the listing. */
  private static final List<Pattern> REVIEW_WORDS =
      List.of(
          Pattern.compile("\\bG\\d{1,3}+(?!\\w)" + DescriptionGapLabels.NOT_A_NAME),
          Pattern.compile("\\bG-label"),
          Pattern.compile("(?i)\\breview(?:['’]s)?\\s(?:feedback|finding|comment|round)"),
          Pattern.compile(
              "(?i)\\b(?:previous|prior|earlier|last|this)\\s(?:review|round|summary|gap|list)"),
          Pattern.compile("(?i)\\b(?:description|carried)\\sgap"));

  /** The clause "and stays open" that ends a gap; group 1 is it with what joins it. */
  private static final Pattern STAYS_OPEN =
      Pattern.compile(
          "(?i)((?:,|\\s[—–-])?\\s(?:and\\sso|and|so)\\s(?:it\\s)?(?:still\\s)?"
              + "(?:stays|remains|is\\sstill)\\sopen)[.!]?$");

  /** What ends a sentence or an introduction before the last sentence of a gap. */
  private static final Pattern SENTENCE_BREAK = Pattern.compile("[.!?:]\\s");

  private static final Pattern PUNCTUATION = Pattern.compile("[.,;:!?]");

  private static final Set<String> OPENS_THE_CLAIM = Set.of("the", "this", "that");

  private static final Set<String> CLAIMS =
      Set.of("claim", "gap", "criterion", "requirement", "statement", "promise");

  private static final Set<String> CLAIM_VERBS =
      Set.of("has", "is", "was", "lacks", "finds", "still");

  private static final Set<String> ARTICLES = Set.of("the", "a", "an", "any");

  private static final Set<String> PREPOSITIONS =
      Set.of("in", "by", "for", "from", "of", "on", "at", "to", "with", "within", "under");

  /** Words that join or carry a second clause, and a dash that stands alone. */
  private static final Set<String> SECOND_CLAUSE =
      Set.of(
          "—", "–", "-", "and", "or", "but", "so", "which", "that", "who", "it", "they", "is",
          "are", "was", "were", "has", "have", "does", "gets");

  /**
   * The most words between two prepositions of a claim's fault, articles aside. A clause about
   * something else takes three of its own (a joining word, a subject and a verb) after at least one
   * of the fault, whichever word joins it.
   */
  private static final int MAX_PHRASE_WORDS = 3;

  /**
   * {@code gap} without its listing notes, and the same text when it has none; empty when it was
   * nothing else.
   */
  static String strip(String gap) {
    var text = withoutStaysOpen(withoutParentheticals(gap));
    return text.equals(gap) ? gap : text.strip();
  }

  /** The parentheticals that hold another one first, read without it, then the innermost. */
  private static String withoutParentheticals(String gap) {
    var masked = masked(gap);
    var nested = new StringBuilder(masked);
    var inner = PARENTHETICAL.matcher(masked);
    while (inner.find()) {
      mask(nested, inner.start(), inner.end(), NESTED);
    }
    var text = withoutParentheticals(gap, nested.toString());
    return withoutParentheticals(text, masked(text));
  }

  private static String withoutParentheticals(String gap, String masked) {
    var parenthetical = PARENTHETICAL.matcher(masked);
    var out = new StringBuilder(gap.length());
    var at = 0;
    while (parenthetical.find()) {
      var start = parenthetical.start(1);
      var kept = withoutNotes(gap.substring(start, parenthetical.end(1)), parenthetical.group(1));
      if (kept == null) {
        continue;
      }
      if (kept.isEmpty()) {
        out.append(gap.substring(at, parenthetical.start()).stripTrailing());
      } else {
        out.append(gap, at, start).append(kept).append(')');
      }
      at = parenthetical.end();
    }
    return out.append(gap, at, gap.length()).toString();
  }

  /**
   * The parts of {@code content} that are no note, joined as they were written; {@code null} when
   * none is one. {@code masked} is the same text with its quotes masked.
   */
  private static String withoutNotes(String content, String masked) {
    var kept = new StringBuilder(content.length());
    var found = false;
    var at = 0;
    for (var end : partEnds(masked)) {
      if (isNote(masked.substring(at, end))) {
        found = true;
      } else {
        kept.append(content, at, end);
      }
      at = end;
    }
    return found ? withoutLeadingSeparator(kept.toString()) : null;
  }

  /** Where each part of {@code masked} ends; the separator before a part belongs to that part. */
  private static Iterable<Integer> partEnds(String masked) {
    var ends = new ArrayList<Integer>();
    var separator = SEPARATOR.matcher(masked);
    while (separator.find()) {
      ends.add(separator.start());
    }
    ends.add(masked.length());
    return ends;
  }

  /** Whether {@code part} is a note, read without a parenthetical inside it. */
  private static boolean isNote(String part) {
    var words = part.replace(String.valueOf(NESTED), "").replaceAll("\\s++", " ");
    var note = OPENING.matcher(withoutLeadingSeparator(words)).replaceFirst("");
    return NOTES.stream().anyMatch(pattern -> pattern.matcher(note).matches())
        || (NOTES_ON_A_REVIEW.stream().anyMatch(pattern -> pattern.matcher(note).matches())
            && REVIEW_WORDS.stream().anyMatch(pattern -> pattern.matcher(note).find()));
  }

  private static String withoutLeadingSeparator(String part) {
    var from = 0;
    while (from < part.length()
        && (Character.isWhitespace(part.charAt(from)) || ",;—–-".indexOf(part.charAt(from)) >= 0)) {
      from++;
    }
    return part.substring(from).stripTrailing();
  }

  /**
   * {@code text} without a closing "and stays open" when all its last sentence says before it is
   * what fault a claim or a gap has: "no test in the changed files". "The socket is reused and
   * stays open" and "has no test, hence the reminder is recreated and stays open" are about the
   * code.
   */
  private static String withoutStaysOpen(String text) {
    var masked = masked(text);
    var clause = STAYS_OPEN.matcher(masked);
    if (!clause.find() || !isClaimAtFault(masked.substring(0, clause.start(1)))) {
      return text;
    }
    return text.substring(0, clause.start(1)) + text.substring(clause.end(1));
  }

  private static boolean isClaimAtFault(String text) {
    var sentence = List.of(SENTENCE_BREAK.split(text, -1)).getLast().strip();
    var words = List.of(sentence.toLowerCase(Locale.ROOT).split("\\s++"));
    if (PUNCTUATION.matcher(sentence).find() || !OPENS_THE_CLAIM.contains(words.getFirst())) {
      return false;
    }
    for (var at = 1; at < words.size() - 2; at++) {
      if (CLAIMS.contains(words.get(at)) && CLAIM_VERBS.contains(words.get(at + 1))) {
        return isFault(words.subList(at + 2, words.size()));
      }
    }
    return false;
  }

  /** Whether {@code words} are short phrases that prepositions join, with no clause among them. */
  private static boolean isFault(List<String> words) {
    var phrase = 0;
    for (var word : words) {
      if (PREPOSITIONS.contains(word)) {
        phrase = 0;
      } else if (!ARTICLES.contains(word)) {
        phrase++;
      }
      if (phrase > MAX_PHRASE_WORDS || SECOND_CLAUSE.contains(word)) {
        return false;
      }
    }
    return true;
  }

  /** {@code text} at the same length, with every character of a code span or a quote masked. */
  private static String masked(String text) {
    var out = new StringBuilder(text);
    for (var span : CodeSpans.spansByLine(text)) {
      mask(out, span.start(), span.end(), QUOTED);
    }
    var quote = QUOTE.matcher(out.toString());
    while (quote.find()) {
      mask(out, quote.start(), quote.end(), QUOTED);
    }
    return out.toString();
  }

  private static void mask(StringBuilder text, int from, int to, char with) {
    for (var i = from; i < to; i++) {
      text.setCharAt(i, with);
    }
  }
}
