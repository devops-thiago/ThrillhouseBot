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

import dev.thiagogonzaga.thrillhousebot.review.HedgeLexicon.Part;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * One sentence of the purpose, parted into clauses, each read once for what it is: a hedge on a
 * claim, a report of what a source says, a statement of what the change does, or anything else
 * (#1703). What the sentence loses follows from the clauses alone ({@link #withoutHedge}), and
 * every doubt keeps it as written.
 */
final class HedgedSentence {

  /** The most words of a short subject: "the described retry with exponential backoff". */
  private static final int MAX_SUBJECT = 8;

  /** The most words before what a source says: "in addition, the linked issue #12 also asks". */
  private static final int MAX_REPORT = 6;

  /** A mark that parts clauses, or a run of anything else but blanks. */
  private static final Pattern TOKEN = Pattern.compile("[,;()—–]|[^\\s\\p{Z},;()—–]++");

  private static final Pattern REFERENCE = Pattern.compile("[^#]*+#\\d++");

  /** An opening quote, a link, a strikethrough or a tag, whose other half a cut could take. */
  private static final Pattern OTHER_MARKUP = Pattern.compile("(?<![\\p{L}\\p{N}])['‘\"“]|[~<\\[]");

  /** The marks that part two clauses which could each be a sentence. */
  private static final Set<String> HARD = Set.of(";", "—");

  /** What a clause is. */
  private enum Kind {
    HEDGE,
    /** A hedge only next to what it points back at: "that remains unconfirmed". */
    BACK,
    /** "No changed file declares …", which can also state a fact: "… any new dependency". */
    DENIAL,
    /** What explains the hedge before it. */
    REASON,
    REPORT,
    CHANGE,
    OTHER
  }

  /**
   * One clause.
   *
   * @param mark the punctuation it opens after, "" at the start and with none
   * @param word the word that joins it to the clause before, "" with none
   * @param start where its mark or word starts in the sentence
   * @param words what it says after both
   */
  private record Clause(String mark, String word, int start, List<String> words) {}

  private final HedgeLexicon lexicon;

  private HedgedSentence(HedgeLexicon lexicon) {
    this.lexicon = lexicon;
  }

  /**
   * {@code sentence} without its hedge: {@code null} when it is nothing else, or a report of a
   * source comes before it; what comes before it when that is a sentence on what the change does;
   * {@code sentence} itself in every other case.
   *
   * @param masked the sentence with its code spans and quotes masked, each index kept
   */
  static String withoutHedge(String sentence, String masked, HedgeLexicon lexicon) {
    var reader = new HedgedSentence(lexicon);
    var clauses = reader.clauses(masked);
    var kinds = clauses.stream().map(reader::kind).toList();
    var first = kinds.size();
    while (first > 0 && Set.of(Kind.HEDGE, Kind.BACK, Kind.REASON).contains(kinds.get(first - 1))) {
      first--;
    }
    if (first == kinds.size() || kinds.get(first) == Kind.REASON) {
      return sentence;
    }
    var before = kinds.subList(0, first);
    if (before.stream().allMatch(kind -> kind == Kind.REPORT || kind == Kind.DENIAL)) {
      var opens = before.isEmpty() ? Kind.HEDGE : Kind.REPORT;
      return kinds.getFirst() == opens && !reader.restricts(clauses, first) && closed(masked)
          ? null
          : sentence;
    }
    var hedge = clauses.get(first);
    var facts = sentence.substring(0, hedge.start()).stripTrailing();
    return kinds.get(first) == Kind.HEDGE
            && reader.partsFacts(hedge)
            && statesChange(clauses.subList(0, first), before)
            && ",;:—–-".indexOf(facts.charAt(facts.length() - 1)) < 0
            && closed(masked.substring(0, hedge.start()))
            && PurposeConformity.stands(facts)
        ? facts + PurposeConformity.terminal(sentence.substring(hedge.start()), facts)
        : sentence;
  }

  /** Whether {@code hedge} opens like a remark on the sentence before: "but", ";" or "(". */
  private boolean partsFacts(Clause hedge) {
    return Set.of(";", "(").contains(hedge.mark()) || is(Part.CONTRAST, List.of(hedge.word()));
  }

  /** Whether the "which" of clause {@code at} may go with a clause inside the one before it. */
  private boolean restricts(List<Clause> clauses, int at) {
    if (at == 0 || !isRelative(clauses.get(at))) {
      return false;
    }
    var words = clauses.get(at - 1).words();
    return IntStream.range(MAX_REPORT, words.size())
        .anyMatch(word -> lexicon.end(Part.SUBORDINATE, words, word) > 0);
  }

  /** Whether {@code text} closes the emphasis it opens, and opens nothing else. */
  private static boolean closed(String text) {
    return ContrastMarkers.EMPHASIS.matcher(text).results().count() % 2 == 0
        && !OTHER_MARKUP.matcher(text).find();
  }

  /**
   * Whether {@code clauses} are a sentence on what the change does: nothing joins the first to one
   * before it, and one says so after the last semicolon or dash, where the sentence now ends.
   */
  private static boolean statesChange(List<Clause> clauses, List<Kind> kinds) {
    if (!clauses.getFirst().word().isEmpty()) {
      return false;
    }
    for (var at = kinds.size() - 1; at >= 0; at--) {
      if (kinds.get(at) == Kind.CHANGE) {
        return true;
      }
      if (HARD.contains(clauses.get(at).mark())) {
        return false;
      }
    }
    return false;
  }

  // The clauses.

  private List<Clause> clauses(String masked) {
    var words = new ArrayList<String>();
    var starts = new ArrayList<Integer>();
    var tokens = TOKEN.matcher(masked);
    while (tokens.find()) {
      var word = word(tokens.group());
      if (!word.isEmpty()) {
        words.add(word);
        starts.add(tokens.start());
      }
    }
    var clauses = new ArrayList<Clause>();
    var from = 0;
    var body = opening(words, 0);
    var at = body;
    while (at < words.size()) {
      if (opens(words, at)) {
        clauses.add(clause(words, starts, from, body, at));
        from = at;
        body = opening(words, at);
        at = body;
      } else {
        at++;
      }
    }
    clauses.add(clause(words, starts, from, body, words.size()));
    // A parenthesis that closes the sentence opens no clause.
    clauses.removeIf(clause -> clause.words().isEmpty() && clause.mark().equals(")"));
    return clauses;
  }

  private static Clause clause(
      List<String> words, List<Integer> starts, int from, int body, int to) {
    var marked = from < body && isMark(words.get(from));
    var joined = from < body && !isMark(words.get(body - 1));
    return new Clause(
        marked ? words.get(from) : "",
        joined ? words.get(body - 1) : "",
        from < starts.size() ? starts.get(from) : 0,
        words.subList(body, to));
  }

  /** {@code token} as the lexicon writes it: a mark, an issue reference as "#", or a word. */
  private static String word(String token) {
    if (token.equals("–") || token.equals("-") || token.equals("--")) {
      return "—";
    }
    if (isMark(token)) {
      return token;
    }
    var from = 0;
    var to = token.length();
    while (from < to && !isInWord(token.charAt(from)) && token.charAt(from) != '#') {
      from++;
    }
    while (from < to && !isInWord(token.charAt(to - 1))) {
      to--;
    }
    var bare = token.substring(from, to).replace('’', '\'');
    return REFERENCE.matcher(bare).matches() ? "#" : CountStatements.fold(bare);
  }

  private static boolean isInWord(char c) {
    return Character.isLetterOrDigit(c) || Character.getType(c) == Character.NON_SPACING_MARK;
  }

  private static boolean isMark(String word) {
    return word.equals(",") || word.equals("(") || word.equals(")") || HARD.contains(word);
  }

  /** Whether word {@code at} opens a clause; a comma does so only with a joining word after it. */
  private boolean opens(List<String> words, int at) {
    var word = words.get(at);
    if (!word.equals(",")) {
      return isMark(word) || lexicon.end(Part.CONTRAST, words, at) > 0;
    }
    return opening(words, at) > at + 1;
  }

  /** Where the clause opening at word {@code at} says something: after its mark and its joiner. */
  private int opening(List<String> words, int at) {
    var next = at < words.size() && isMark(words.get(at)) ? at + 1 : at;
    var joiner = lexicon.end(Part.JOINER, words, next);
    var joins =
        lexicon.end(Part.CONTRAST, words, next) > 0
            || lexicon.end(Part.RELATIVE, words, next) > 0
            || (joiner > 0 && lexicon.end(Part.SHORT, words, joiner) > 0);
    return joins ? next + 1 : next;
  }

  // What a clause is.

  private Kind kind(Clause clause) {
    var words = clause.words();
    if (is(Part.REASON, words) && (clause.mark().equals("(") || isRelative(clause))) {
      return Kind.REASON;
    }
    var body = after(Part.INTRO, words);
    var stated = after(Part.LEAD, body);
    if (stated.size() < body.size() && saysChange(stated)) {
      return Kind.CHANGE;
    }
    if (is(Part.REPORT, body)) {
      return namesChange(body) ? Kind.OTHER : Kind.REPORT;
    }
    var denial = lexicon.end(Part.DENIAL, body, 0);
    if (denial > 0) {
      var pointsBack = isRelative(clause) ? denial == body.size() : holds(Part.POINTER, body);
      return pointsBack ? Kind.BACK : Kind.DENIAL;
    }
    return hedgeKind(body);
  }

  private Kind hedgeKind(List<String> words) {
    if (lexicon.end(Part.INSTRUCTION, words, 0) == words.size() || isBack(words)) {
      return Kind.BACK;
    }
    if (hedgesClaim(words) || hedgesSubject(words)) {
      return Kind.HEDGE;
    }
    return saysChange(words) ? Kind.CHANGE : Kind.OTHER;
  }

  private boolean saysChange(List<String> words) {
    return is(Part.CHANGE, words) || is(Part.CHANGE_SUBJECT, words);
  }

  /** Whether a report goes on with the change as a subject of its own: "…, this change adds". */
  private boolean namesChange(List<String> report) {
    for (var at = 1; at < report.size(); at++) {
      var joined = report.get(at - 1).equals(",") || lexicon.end(Part.JOINER, report, at - 1) > 0;
      if (joined && lexicon.end(Part.CHANGE_SUBJECT, report, at) > 0) {
        return true;
      }
    }
    return false;
  }

  /** "That remains unconfirmed", "those claims are not shown by the changed files". */
  private boolean isBack(List<String> words) {
    return isHedge(words, lexicon.end(Part.BACK, words, 0), true);
  }

  /** "The description's claim that … is not shown", however much the claim says. */
  private boolean hedgesClaim(List<String> words) {
    var claim = lexicon.end(Part.CLAIM, words, 0);
    if (claim < 0) {
      return false;
    }
    for (var at = claim; at < words.size(); at++) {
      if (isHedge(words, at, true) || lexicon.end(Part.UNSHOWN, words, at) == words.size()) {
        return true;
      }
    }
    return false;
  }

  /** "The flag itself is unconfirmed by the files listed", "the described retry is unconfirmed". */
  private boolean hedgesSubject(List<String> words) {
    if (!is(Part.SHORT, words)) {
      return false;
    }
    var described = false;
    for (var at = 1; at < Math.min(words.size(), MAX_SUBJECT + 1); at++) {
      if (isHedge(words, at, described) || lexicon.end(Part.INTENT, words, at) == words.size()) {
        return true;
      }
      if (lexicon.end(Part.INNER, words, at) > 0 || lexicon.end(Part.SUBORDINATE, words, at) > 0) {
        return false;
      }
      described |= lexicon.end(Part.DESCRIBED, words, at) > 0;
    }
    return false;
  }

  /**
   * Whether the words from {@code at} to the last say that their subject is not backed. One that is
   * {@code tied} to a source may be so by anything read, or, when it is unconfirmed, by nothing
   * named; any other only by the changed files, since a booking can be unconfirmed too.
   */
  private boolean isHedge(List<String> words, int at, boolean tied) {
    var unconfirmed = lexicon.end(Part.UNCONFIRMED, words, at);
    var end = Math.max(unconfirmed, lexicon.end(Part.UNSHOWN, words, at));
    if (end < 0) {
      return false;
    }
    return tied && unconfirmed == words.size()
        || lexicon.end(tied ? Part.READ : Part.BY_FILES, words, end) == words.size();
  }

  private boolean isRelative(Clause clause) {
    return is(Part.RELATIVE, List.of(clause.word()));
  }

  private boolean is(Part part, List<String> words) {
    return lexicon.end(part, words, 0) > 0;
  }

  private boolean holds(Part part, List<String> words) {
    return IntStream.range(0, words.size()).anyMatch(at -> lexicon.end(part, words, at) > 0);
  }

  /** {@code words} after the phrases of {@code part} they open with. */
  private List<String> after(Part part, List<String> words) {
    var from = 0;
    for (var end = 0; end >= 0; end = lexicon.end(part, words, from)) {
      from = end;
    }
    return words.subList(from, words.size());
  }
}
