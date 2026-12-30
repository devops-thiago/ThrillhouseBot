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
import java.util.function.Function;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Removes the summary prompt's carried-gap labels from description gaps (#970). The summary call
 * sees the gaps an earlier round listed as "G1: …", "G2: …" (#923) so it can name the resolved ones
 * in {@code addressed_gaps}; a model that echoes a label into {@code description_gaps} would put
 * "G1:" — or a bullet that is only "G1" — in front of a reviewer who never saw the prompt.
 *
 * <p>Only a leading label in the prompt's shapes is removed: "G1:", "G1 — …", "[G1]", "(G1)", or a
 * gap that is nothing but a label, which is dropped. A bare "G1" followed by more words is left
 * alone, because that is also how a gap about the G1 garbage collector starts, and a gap that
 * starts with an ordinary word ("Gateway retries …") never matches. {@code addressed_gaps} is not
 * touched: there the labels are the answer.
 *
 * <p>{@link #stripIssued} goes further, and only where the labels are known to be in play: when a
 * round put carried gaps labelled G1…Gk to the call, a label {@code G<n>} with {@code n ≤ k} is a
 * reference to one of them wherever it sits (#974), so a gap that uses it as its subject ("G2
 * stands partially unaddressed: …") or cites it mid-sentence ("as in G2", "(see G1)") is rewritten
 * too. Two shapes stay names even then: a label followed by an all-caps word ("G1 GC", "G1 JVM")
 * and one joined to a word by a hyphen ("G1-specific").
 */
public final class DescriptionGapLabels {

  private DescriptionGapLabels() {}

  /**
   * The leading label shapes, each kept simple on its own: "[G1]" and "(G1)", either followed by an
   * optional colon or dash; and a bare "G1" followed by a colon, a dash that ends the gap or is
   * followed by a space, or nothing at all.
   */
  private static final List<Pattern> LEADING_LABELS =
      List.of(
          Pattern.compile("^\\s*\\[\\s*G\\d{1,3}\\s*]\\s*[:\\-–—]?"),
          Pattern.compile("^\\s*\\(\\s*G\\d{1,3}\\s*\\)\\s*[:\\-–—]?"),
          Pattern.compile("^\\s*G\\d{1,3}\\s*(?::|[-–—](?=\\s|$)|$)"));

  /**
   * {@code gaps} in order, each without its leading label and without what it says about its own
   * listing ({@link GapListingNotes}, #1772); a gap that was only that is dropped. Every other gap,
   * a blank one included, is kept as it is. Every summary built and every gap read back from a
   * posted one comes through here, so a gap carried with such a note loses it too.
   */
  public static List<String> stripAll(List<String> gaps) {
    var stripped = new ArrayList<String>(gaps.size());
    for (var gap : gaps) {
      var end = labelEnd(gap);
      var text = GapListingNotes.strip(end < 0 ? gap : gap.substring(end).strip());
      if (!text.isEmpty() || gap.isEmpty()) {
        stripped.add(text);
      }
    }
    return stripped;
  }

  /** Where the leading label of {@code gap} ends, or -1 when it has none. */
  private static int labelEnd(String gap) {
    for (var shape : LEADING_LABELS) {
      var label = shape.matcher(gap);
      if (label.find()) {
        return label.end();
      }
    }
    return -1;
  }

  /** One label, not part of a longer word ("G1-specific", "XG1", "G12a"). */
  private static final String LABEL = "(?<![\\w-])G\\d{1,3}";

  /** One label or several joined ("G1 and G2", "G1, G3", "G1/G2"). */
  private static final String LABELS =
      LABEL + "(?:\\s*+(?:[,/&]|and|or)\\s*+G\\d{1,3}){0,9}+(?!\\w)(?!-\\w)";

  /**
   * Not followed by an all-caps word: "G1 GC", "G1 JVM" name the garbage collector, not a gap, even
   * in a round that issued G1.
   */
  static final String NOT_A_NAME = "(?!\\s+[A-Z]{2,}\\b)";

  /** The words that point the reader at a label, in a parenthetical or a closing phrase alike. */
  private static final String POINTERS = "as in|as with|as per|same as|like|see|cf\\.?|per";

  private static final Pattern LABEL_NUMBER = Pattern.compile("G(\\d{1,3})");

  /** A parenthetical: group 1 the space before "(", group 2 its content, as in "(see G1)". */
  private static final Pattern PARENTHETICAL = Pattern.compile("(?<!\\s)(\\s*)\\(([^()\\n]*)\\)");

  /** A label cited inside a parenthetical, with the pointer word before it: "see G1", "G1". */
  private static final Pattern CITED_LABEL =
      Pattern.compile("(?:(?:" + POINTERS + ")\\s+)?(" + LABELS + ")" + NOT_A_NAME);

  /** What divides a parenthetical into parts: a comma, a semicolon or a spaced dash. */
  private static final Pattern PART_SEPARATOR = Pattern.compile("[,;]|(?<=\\s)[—–-](?=\\s)");

  /** What a parenthetical keeps at its start once its labels are gone: separators only. */
  private static final Pattern LEADING_SEPARATORS = Pattern.compile("^[\\s,;:—–-]+");

  /** The same at its end. */
  private static final Pattern TRAILING_SEPARATORS =
      Pattern.compile("(?<![\\s,;:—–-])[\\s,;:—–-]+$");

  /** Labels that close their clause: "G2." in ", as in G2.", "G1;" in "same as G1;". */
  private static final Pattern CLAUSE_END_LABELS =
      Pattern.compile("(" + LABELS + ")(?=\\s*+(?:[.,;:)]|$))");

  /**
   * The pointer words right before a label, with the comma or space in front of them: ", as in ", "
   * same as ", " see ". With the label they make a reference phrase, which only points the reader
   * at the label, so the sentence stands without it.
   */
  private static final Pattern POINTER_BEFORE =
      Pattern.compile("(?:,\\s*+|(?<!\\s)\\s++)(?:" + POINTERS + ")\\s++$");

  /**
   * A gap led by a label and a short status clause about it, then a colon or a spaced dash: "G2
   * stands partially unaddressed: X", "**G1 still open** — X". Group 2 is the label(s), group 3 the
   * clause, group 4 the gap itself.
   */
  private static final Pattern LEADING_STATUS =
      Pattern.compile(
          "(?s)^\\s*([*_]{0,2})("
              + LABELS
              + ")"
              + NOT_A_NAME
              + "([^:—–*_\\n.]{0,80}?)\\1\\s*(?::|\\s[-—–]\\s)\\s*(\\S.*)$");

  /** A gap that opens with a label as its subject; group 2 is the word after it. */
  private static final Pattern LEADING_SUBJECT =
      Pattern.compile("^\\s*(" + LABELS + ")" + NOT_A_NAME + "\\s+(\\p{L}+)");

  /** A label anywhere else. */
  private static final Pattern BARE = Pattern.compile("(" + LABELS + ")" + NOT_A_NAME);

  /** The most words a leading status clause has, so a whole sentence is never taken for one. */
  private static final int MAX_STATUS_WORDS = 6;

  /** Words that make a leading label the subject of a sentence about that gap. */
  private static final Set<String> SUBJECT_VERBS =
      Set.of(
          "is",
          "are",
          "was",
          "were",
          "remains",
          "remain",
          "stays",
          "stay",
          "stands",
          "stand",
          "still",
          "persists",
          "persist",
          "continues",
          "continue",
          "has",
          "have",
          "also",
          "only",
          "lacks",
          "lack",
          "needs",
          "need",
          "covers",
          "cover",
          "applies",
          "apply");

  private static final String ARTICLE = "a ";

  private static final String REFERENT = ARTICLE + "previously listed gap";

  /**
   * A possessive ("summary's", "summary’s", the plural "reviewers'", "its", "their") or a
   * determiner ("the", "this", "that") right before a label, which already gives it the article the
   * referent would add. Group 1 is the word when it is one of the listed ones. Word characters and
   * blanks are Unicode ones, so "résumé’s G1" and a non-breaking space count too.
   */
  private static final Pattern DETERMINER_BEFORE =
      Pattern.compile(
          "(?:(?<![\\w'’])(the|this|that|its|their)|\\w(?:['’]s|s['’]))\\s++$",
          Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS);

  /** How far before a label {@link #DETERMINER_BEFORE} looks: the longest word and its blanks. */
  private static final int DETERMINER_REACH = 32;

  /**
   * The word after a label, past one parenthetical that may stand between them ("G1 (x) is"), which
   * may wrap onto another line and hold one level of parentheses of its own ("G1 (a (b)) is");
   * group 1 is the word.
   */
  private static final Pattern WORD_AFTER =
      Pattern.compile(
          "\\s*+(?:\\((?:[^()]++|\\([^()]*+\\))*+\\)\\s*+)?(\\p{L}++)",
          Pattern.UNICODE_CHARACTER_CLASS);

  /** "gap" or "gaps" right after a label, which the referent already says: "the G1 gap". */
  private static final Pattern GAP_AFTER =
      Pattern.compile("\\s++gaps?\\b", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

  private static final String REFERENTS = "previously listed gaps";

  private static final Pattern SPACES = Pattern.compile("[ \\t]{2,}");

  private static final Pattern SPACE_BEFORE_PUNCTUATION = Pattern.compile("(?<!\\s)\\s+([,.;:)])");

  private static final Pattern DOUBLED_COMMA = Pattern.compile(",\\s*([,.;:])");

  private static final Pattern LEADING_PUNCTUATION = Pattern.compile("^[\\s,;:]+");

  /**
   * {@code gaps} with every reference to a label the round issued removed or rewritten (#974);
   * {@code issued} is how many carried gaps the call saw, labelled G1…G{@code issued}. With none
   * issued the gaps are returned as they are, so "G1 GC is…" in a round that carried nothing is
   * never touched; a label past {@code issued} is not one of this round's and is left as well.
   *
   * <p>The rewrites, in order: a parenthetical loses the labels it cites, and is dropped when
   * nothing else was in it ("(see G1)"), while "(G1, still not addressed)" keeps "(still not
   * addressed)"; a reference phrase that closes its clause (", as in G2") is dropped; a leading
   * label with a short status clause before a colon or dash ("G2 stands partially unaddressed: X")
   * leaves only the gap itself, "X", since the clause describes the label's status, which the
   * carried gap listed next to it already shows; a leading label that is a sentence's subject ("G2
   * remains open because …") becomes "A previously listed gap"; any other label becomes "a
   * previously listed gap" in place, or "previously listed gap" after a possessive or a determiner
   * ("the earlier summary's previously listed gap"). A gap left with nothing but punctuation is
   * dropped.
   */
  public static List<String> stripIssued(List<String> gaps, int issued) {
    if (issued <= 0) {
      return gaps;
    }
    var stripped = new ArrayList<String>(gaps.size());
    for (var gap : gaps) {
      var text = withoutIssuedLabels(gap, issued);
      if (text == null) {
        stripped.add(gap);
      } else if (!text.isEmpty()) {
        stripped.add(text);
      }
    }
    return stripped;
  }

  /** {@code gap} rewritten without its issued labels; {@code null} when it cites none. */
  private static String withoutIssuedLabels(String gap, int issued) {
    var text =
        PARENTHETICAL
            .matcher(gap)
            .replaceAll(m -> Matcher.quoteReplacement(withoutCitedLabels(m, issued)));
    text = withoutReferencePhrases(text, issued);
    var status = LEADING_STATUS.matcher(text);
    if (status.matches()
        && allIssued(status.group(2), issued)
        && words(status.group(3)) <= MAX_STATUS_WORDS) {
      text = status.group(4);
    }
    var subject = LEADING_SUBJECT.matcher(text);
    if (subject.lookingAt() && allIssued(subject.group(1), issued)) {
      var verb = SUBJECT_VERBS.contains(subject.group(2).toLowerCase(Locale.ROOT));
      var lead = verb ? referent(subject.group(1)) + " " : "";
      text = lead + text.substring(subject.start(2));
    }
    text = withoutBareLabels(text, issued);
    if (text.equals(gap)) {
      return null;
    }
    return capitalized(tidy(text));
  }

  /**
   * A parenthetical without the issued labels it cites: gone when nothing else was in it ("(see
   * G1)"), otherwise kept with the rest of its words ("(G1, still not addressed)" → "(still not
   * addressed)"). Its parts are read one by one, between separators, and a part whose label
   * finishes or starts a phrase goes whole, so "(carried from the earlier review as G1, still
   * open)" keeps "(still open)" instead of leaving "as" dangling (#1095). One that cites no issued
   * label is returned as it was.
   */
  private static String withoutCitedLabels(MatchResult parenthetical, int issued) {
    var content = parenthetical.group(2);
    if (replace(CITED_LABEL, content, issued, m -> "").equals(content)) {
      return parenthetical.group();
    }
    var parts = new ArrayList<String>();
    var separators = new ArrayList<String>();
    var divider = PART_SEPARATOR.matcher(content);
    int at = 0;
    while (divider.find()) {
      parts.add(content.substring(at, divider.start()));
      // Rejoined in the shape it was written: "a, b", "a — b".
      var mark = divider.group();
      separators.add(",;".contains(mark) ? mark + " " : " " + mark + " ");
      at = divider.end();
    }
    parts.add(content.substring(at));
    var kept = new StringBuilder();
    for (int i = 0; i < parts.size(); i++) {
      var part = parts.get(i);
      if (labelInAPhrase(part, issued)) {
        continue;
      }
      part = replace(CITED_LABEL, part, issued, m -> "").strip();
      if (!part.isEmpty()) {
        kept.append(kept.isEmpty() ? "" : separators.get(i - 1)).append(part);
      }
    }
    var rest = TRAILING_SEPARATORS.matcher(LEADING_SEPARATORS.matcher(kept).replaceFirst(""));
    var text = rest.replaceFirst("");
    return text.isEmpty() ? "" : parenthetical.group(1) + "(" + text + ")";
  }

  /**
   * Whether an issued label in a parenthetical's {@code content} is joined to a word by a blank
   * alone, on either side: the label finishes a phrase ("as G1") or starts one, which its removal
   * would leave dangling. A label set off by a separator or the parenthesis is not.
   */
  private static boolean labelInAPhrase(String content, int issued) {
    var labels = CITED_LABEL.matcher(content);
    while (labels.find()) {
      if (allIssued(labels.group(1), issued)
          && (wordBeside(content, labels.start() - 1, -1)
              || wordBeside(content, labels.end(), 1))) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether the first character from {@code at}, stepping by {@code step} past blanks and tabs, is
   * a word.
   */
  private static boolean wordBeside(String text, int at, int step) {
    var i = at;
    while (i >= 0 && i < text.length() && Character.isWhitespace(text.charAt(i))) {
      i += step;
    }
    return i != at && i >= 0 && i < text.length() && Character.isLetterOrDigit(text.charAt(i));
  }

  /** {@code text} without the reference phrases that cite issued labels and close a clause. */
  private static String withoutReferencePhrases(String text, int issued) {
    var kept = new StringBuilder(text.length());
    var from = 0;
    var labels = CLAUSE_END_LABELS.matcher(text);
    while (labels.find()) {
      var pointer = POINTER_BEFORE.matcher(text).region(from, labels.start());
      if (allIssued(labels.group(1), issued) && pointer.find()) {
        kept.append(text, from, pointer.start());
        from = labels.end();
      }
    }
    return kept.append(text, from, text.length()).toString();
  }

  /**
   * {@code text} with every label cluster left after the other rewrites said in words. After a
   * possessive or a determiner ("the earlier summary's G1", "the G1 gap", "this G2") the referent
   * goes in without its article, so the sentence never reads "the a previously listed gap", and a
   * "gap" after the label goes, since the referent says it ("the G1 gap" → "the previously listed
   * gap"). A "that" followed by a verb, directly or past one parenthetical, opens a clause ("says
   * that G1 is open", "says that G1 (x) is open") and keeps the article (#1398). The determiner
   * covers every label of a cluster, so "the G3 and G1 gap" with only G1 issued reads "the G3 and
   * previously listed gap", and the "gap" goes whenever the cluster's last label was issued.
   */
  private static String withoutBareLabels(String text, int issued) {
    var out = new StringBuilder(text.length());
    var at = 0;
    var labels = BARE.matcher(text);
    while (labels.find()) {
      var cluster = labels.group(1);
      var end = labels.end();
      var determined = determined(text, labels.start(), end);
      var words = rewrittenInPlace(cluster, issued, determined);
      if (determined && lastIssued(cluster, issued)) {
        var gap = GAP_AFTER.matcher(text).region(end, text.length()).useTransparentBounds(true);
        if (gap.lookingAt()) {
          end = gap.end();
        }
      }
      out.append(text, at, labels.start()).append(words);
      at = end;
    }
    return out.append(text, at, text.length()).toString();
  }

  /** Whether the last label of {@code cluster} is one of G1…G{@code issued}. */
  private static boolean lastIssued(String cluster, int issued) {
    var numbers = LABEL_NUMBER.matcher(cluster);
    var last = "";
    while (numbers.find()) {
      last = numbers.group();
    }
    return allIssued(last, issued);
  }

  /**
   * Whether the label between {@code start} and {@code end} follows a possessive or a determiner,
   * and is not the subject of a clause "that" opens.
   */
  private static boolean determined(String text, int start, int end) {
    var before =
        DETERMINER_BEFORE
            .matcher(text)
            .region(Math.max(0, start - DETERMINER_REACH), start)
            .useTransparentBounds(true);
    if (!before.find()) {
      return false;
    }
    if (!"that".equalsIgnoreCase(before.group(1))) {
      return true;
    }
    var after = WORD_AFTER.matcher(text).region(end, text.length());
    return !(after.lookingAt() && SUBJECT_VERBS.contains(after.group(1).toLowerCase(Locale.ROOT)));
  }

  /**
   * A label cluster left after the other rewrites, said in words: the referent when every label in
   * it was issued, otherwise each issued label on its own ("G1 and G3" with only G1 issued becomes
   * "a previously listed gap and G3"), so an issued label never survives next to one that was not.
   * When {@code determined}, no referent carries an article.
   */
  private static String rewrittenInPlace(String cluster, int issued, boolean determined) {
    var single = determined ? REFERENT.substring(ARTICLE.length()) : REFERENT;
    if (allIssued(cluster, issued)) {
      var words = referent(cluster);
      return determined && words.equals(REFERENT) ? single : words;
    }
    return LABEL_NUMBER
        .matcher(cluster)
        .replaceAll(m -> allIssued(m.group(), issued) ? single : m.group());
  }

  /** {@code text} with each match whose labels were all issued replaced as {@code with} says. */
  private static String replace(
      Pattern pattern, String text, int issued, Function<MatchResult, String> with) {
    return pattern
        .matcher(text)
        .replaceAll(
            m ->
                Matcher.quoteReplacement(
                    allIssued(m.group(1), issued) ? with.apply(m) : m.group()));
  }

  /** Whether every label in {@code labels} is one of G1…G{@code issued}. */
  private static boolean allIssued(String labels, int issued) {
    var numbers = LABEL_NUMBER.matcher(labels);
    while (numbers.find()) {
      var n = Integer.parseInt(numbers.group(1));
      if (n < 1 || n > issued) {
        return false;
      }
    }
    return true;
  }

  /** The words standing in for {@code labels}: one gap or several. */
  private static String referent(String labels) {
    var numbers = LABEL_NUMBER.matcher(labels);
    var count = 0;
    while (numbers.find()) {
      count++;
    }
    return count > 1 ? REFERENTS : REFERENT;
  }

  private static int words(String clause) {
    var trimmed = clause.strip();
    return trimmed.isEmpty() ? 0 : trimmed.split("\\s+").length;
  }

  private static String tidy(String text) {
    var tidied = SPACES.matcher(text).replaceAll(" ");
    tidied = SPACE_BEFORE_PUNCTUATION.matcher(tidied).replaceAll("$1");
    tidied = DOUBLED_COMMA.matcher(tidied).replaceAll("$1");
    tidied = LEADING_PUNCTUATION.matcher(tidied).replaceAll("");
    tidied = tidied.strip();
    return tidied.matches("[\\p{P}\\s]*") ? "" : tidied;
  }

  private static String capitalized(String text) {
    return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
  }
}
