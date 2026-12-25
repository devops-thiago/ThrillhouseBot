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

import dev.thiagogonzaga.thrillhousebot.review.HedgeLexicon.Role;
import java.util.BitSet;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * One sentence of the purpose read for a hedge on a claim of the PR description or a linked issue
 * (#1703), clause by clause and without a parse. A hedge is a clause that
 *
 * <ul>
 *   <li>says a claim, or a short subject the sentence ties to a source, is unconfirmed or not shown
 *       ("the flag itself is unconfirmed by the files listed");
 *   <li>says the changed files do not show it ("which no changed file declares");
 *   <li>says it is only the author's intent, or tells the reader to treat it so.
 * </ul>
 *
 * <p>The clause must open with that subject, so a sentence whose own verb is about the code ("Marks
 * unconfirmed bookings", "Cuts a claim that is not shown") holds none. Only hedges that run to the
 * end of the sentence are cut: one followed by anything else, which may be a fact, stays.
 */
final class HedgedSentence {

  /** The most words a short subject holds: "the described retry with exponential backoff". */
  private static final int MAX_SUBJECT = 9;

  /** The most words that may name what does not confirm a claim: "by the scan-decision code". */
  private static final int MAX_COMPLEMENT = 8;

  /** The most words between "treat" and "as". */
  private static final int MAX_OBJECT = 6;

  /** One mark of asterisk emphasis, opening or closing. */
  private static final Pattern EMPHASIS = Pattern.compile("\\*++");

  private final String sentence;
  private final String masked;
  private final HedgeLexicon lexicon;
  private final PlainWords words;
  private final Set<Hedge> tried = new HashSet<>();

  /** Every word that {@link #opensPredicate}, found once however many clauses look for one. */
  private final BitSet predicates = new BitSet();

  private final boolean namesSource;
  private final boolean namesClaim;

  /** A hedge from its clause's start to {@code end}; {@code read}: it names what was read. */
  private record Hedge(int end, boolean read) {}

  /** What a claim is said not to be shown by: where it ends, and how firmly it is the review's. */
  private record Evidence(int end, boolean files, boolean by) {}

  private HedgedSentence(String sentence, String masked, HedgeLexicon lexicon) {
    this.sentence = sentence;
    this.masked = masked;
    this.lexicon = lexicon;
    this.words = PlainWords.of(masked);
    IntStream.range(0, words.size()).filter(this::opensPredicate).forEach(predicates::set);
    var size = words.size();
    this.namesSource =
        holds(Role.REPORT, 0, size) || holds(Role.CLAIM, 0, size) || holds(Role.INTENT, 0, size);
    this.namesClaim = namesSource || holds(Role.CLAIMED, 0, size) || holds(Role.OWNER, 0, size);
  }

  /**
   * {@code sentence} without the hedge that closes it when the clause before it says what the
   * change does, {@code null} when the whole sentence goes, and {@code sentence} itself when it
   * holds no closing hedge.
   *
   * @param masked the sentence with its code spans and quotes masked, each index kept
   */
  static String withoutHedge(String sentence, String masked, HedgeLexicon lexicon) {
    return new HedgedSentence(sentence, masked, lexicon).withoutHedge();
  }

  private String withoutHedge() {
    var hedge = hedgeAt(afterOpeners(0), false);
    if (hedge != null && closes(hedge)) {
      return null;
    }
    for (var at = 1; at < words.size(); at++) {
      if (opensClause(at)) {
        hedge = hedgeAt(afterOpeners(at + 1), false);
        if (hedge != null && closes(hedge)) {
          return before(at);
        }
      }
    }
    return sentence;
  }

  // What is left of the sentence.

  /** What to post of the sentence once the hedge that word {@code at} opens is cut. */
  private String before(int at) {
    if (is(Role.CONDITION, 0)) {
      return sentence;
    }
    var first = afterOpeners(0);
    if (first >= at || !saysWhatTheChangeDoes(first, at)) {
      return null;
    }
    if (is(Role.BOUND_CONCESSION, 0)) {
      return sentence;
    }
    var facts = sentence.substring(0, words.start(at)).stripTrailing();
    if (!balanced(masked.substring(0, words.start(at)))) {
      return sentence;
    }
    if (is(Role.CONCESSION, 0)) {
      facts = capitalized(facts.substring(words.start(1)));
    }
    return facts + PurposeConformity.terminal(sentence.substring(words.start(at)), facts);
  }

  private static String capitalized(String text) {
    return text.substring(0, 1).toUpperCase(Locale.ROOT) + text.substring(1);
  }

  /** Whether {@code facts} close every parenthesis and asterisk emphasis they open. */
  private static boolean balanced(String facts) {
    var open = facts.chars().filter(c -> c == '(').count();
    var closed = facts.chars().filter(c -> c == ')').count();
    return open == closed && EMPHASIS.matcher(facts).results().count() % 2 == 0;
  }

  /**
   * Whether the clauses from word {@code first} to {@code end} say what the change does, rather
   * than only what a source says of it, which would read as the change's own behaviour once the
   * hedge is gone. After a report, a clause counts when a semicolon, a dash or a "but" opens it, or
   * when the change is its subject: any other goes on with what the source says.
   */
  private boolean saysWhatTheChangeDoes(int first, int end) {
    if (!reports(first)) {
      return true;
    }
    for (var at = first + 1; at < end; at++) {
      if (opensClause(at)) {
        var next = afterOpeners(at + 1);
        var apart = isHardBreak(at) || is(Role.CONTRAST, at) || is(Role.CONTRAST, at + 1);
        if (next < end && (is(Role.CHANGE, next) || (apart && !reports(next)))) {
          return true;
        }
      }
    }
    return false;
  }

  /** Whether the clause at {@code at} is about a source, a hedge or the review. */
  private boolean reports(int at) {
    return is(Role.REPORT, at)
        || is(Role.REPORT_ON, at)
        || is(Role.REVIEW, at)
        || hedgeAt(at, false) != null;
  }

  // The end of the sentence.

  /** Whether nothing but hedges, and what explains them, follows {@code first}. */
  private boolean closes(Hedge first) {
    var hedge = first;
    while (hedge != null) {
      var end = hedge.end();
      while (is(end, ")")) {
        end++;
      }
      if (end >= words.size()) {
        return true;
      }
      // A hedge read before led to a fact from here on, and still does.
      hedge = tried.add(new Hedge(end, hedge.read())) ? next(end, hedge.read()) : null;
    }
    return false;
  }

  /** The hedge, or what explains the one before, that word {@code at} opens; else {@code null}. */
  private Hedge next(int at, boolean read) {
    var hedge = hedgeAfter(at);
    if (hedge != null) {
      return new Hedge(hedge.end(), read || hedge.read());
    }
    var explained = afterExplanation(at, read);
    return explained < 0 ? null : new Hedge(explained, read);
  }

  /** The hedge the clause opened at word {@code at} holds, after another one. */
  private Hedge hedgeAfter(int at) {
    if (opensClause(at)) {
      return hedgeAt(afterOpeners(at + 1), true);
    }
    return is(Role.JOINER, at) ? hedgeAt(afterOpeners(at), true) : null;
  }

  /**
   * Where what explains a hedge ends, when that opens at {@code at}: a pointer to the gaps, a
   * second predicate of the same subject ("and is listed as a gap") or, once the hedge named what
   * was {@code read}, a reason ("which only declares a send path"). -1 for anything else, and for a
   * reason about the change itself, which is a fact.
   */
  private int afterExplanation(int at, boolean read) {
    if (is(Role.SECOND_PREDICATE, at)) {
      return clauseEnd(at + 2);
    }
    var from = isBreak(at) && !is(at, ":") ? at + 1 : at;
    if (is(Role.SEE, from)) {
      return clauseEnd(from + 1);
    }
    return read && is(Role.REASON, from) && !is(Role.CHANGE, from + 1) ? clauseEnd(from + 1) : -1;
  }

  /** Where the clause holding word {@code at} ends: at a break a new clause follows. */
  private int clauseEnd(int at) {
    var end = at;
    while (end < words.size()
        && !isHardBreak(end)
        && !is(end, ")")
        && !is(Role.CONTRAST, end)
        && !(is(end, ",") && is(Role.JOINER, end + 1))) {
      end++;
    }
    return end;
  }

  // The hedges.

  /**
   * The hedge the clause at {@code at} holds, or {@code null}.
   *
   * @param chained the clause follows a hedge, so "that" in it means the claim hedged there
   */
  private Hedge hedgeAt(int at, boolean chained) {
    if (at >= words.size()) {
      return null;
    }
    var hedge = instruction(at);
    if (hedge == null && namesClaim) {
      hedge = deniedByFiles(at);
    }
    if (hedge == null && namesClaim && is(Role.IMPERSONAL, at)) {
      hedge = new Hedge(clauseEnd(lexicon.end(Role.IMPERSONAL, words, at)), true);
    }
    if (hedge == null) {
      hedge = reportOfAnUnshownThing(at);
    }
    return hedge == null ? predicated(at, chained) : hedge;
  }

  /** "Treat it as the author's stated intent only", "treat it as unconfirmed". */
  private Hedge instruction(int at) {
    var from = lexicon.end(Role.TREAT, words, at);
    if (from < 0) {
      return null;
    }
    for (var as = from; as < Math.min(words.size(), from + MAX_OBJECT) && !isBreak(as); as++) {
      if (is(Role.AS, as)) {
        return treatedAs(as + 1);
      }
    }
    return null;
  }

  /** What a claim is treated as from word {@code at} on, when that is an intent or unconfirmed. */
  private Hedge treatedAs(int at) {
    var intent = lexicon.end(Role.INTENT, words, at);
    if (intent > 0) {
      return endsClause(intent) ? new Hedge(intent, true) : null;
    }
    var end = lexicon.end(Role.UNCONFIRMED_WORD, words, at);
    if (end < 0 || !namesSource) {
      return null;
    }
    var evidence = evidence(end);
    if (evidence != null) {
      return new Hedge(evidence.end(), true);
    }
    return endsClause(end) ? new Hedge(end, false) : null;
  }

  /** "(which) no changed file declares …", "(that) the changed files do not show …". */
  private Hedge deniedByFiles(int at) {
    var from = is(Role.RELATIVE, at) ? at + 1 : at;
    var none = lexicon.end(Role.NO_FILE, words, from);
    if (none > 0) {
      var in = lexicon.end(Role.IN, words, none);
      var list = in < 0 ? -1 : lexicon.end(Role.FILES, words, in);
      var verb = lexicon.end(Role.SHOWS, words, Math.max(none, list));
      return verb < 0 ? null : new Hedge(clauseEnd(verb), true);
    }
    var verb = afterSubject(Role.FILES, Role.FILES_DENY, from);
    if (verb < 0) {
      verb = afterSubject(Role.CODE, Role.CODE_DENIES, from);
    }
    return verb < 0 ? null : new Hedge(clauseEnd(verb), true);
  }

  private int afterSubject(Role subject, Role predicate, int at) {
    var end = lexicon.end(subject, words, at);
    return end < 0 ? -1 : lexicon.end(predicate, words, end);
  }

  /** "The description claims a retry that is not shown by the changed files". */
  private Hedge reportOfAnUnshownThing(int at) {
    var from = lexicon.end(Role.REPORT, words, at);
    if (from < 0) {
      return null;
    }
    var end = clauseEnd(from);
    for (var next = from; next < end; next++) {
      var hedge = restriction(next);
      if (hedge != null) {
        return hedge;
      }
    }
    return null;
  }

  /** The relative clause or participle at {@code at} saying the noun before it is not shown. */
  private Hedge restriction(int at) {
    var relative = is(Role.RELATIVE, at);
    var denied = relative ? deniedByFiles(at) : null;
    if (denied != null) {
      return denied;
    }
    var end = relative ? unbacked(at + 1) : lexicon.end(Role.UNSHOWN_PARTICIPLE, words, at);
    var evidence = end < 0 ? null : evidence(end);
    // A page of the author's product can leave a file out of its own list of changed files.
    return evidence != null && evidence.files() && (evidence.by() || !inFileList(end))
        ? new Hedge(evidence.end(), true)
        : null;
  }

  private boolean inFileList(int at) {
    return is(Role.FILE_LIST, lexicon.end(Role.IN, words, at));
  }

  /** The hedge whose subject opens at {@code at} and whose predicate says it is one. */
  private Hedge predicated(int at, boolean chained) {
    var claim = claimEnd(at);
    var limit = claim < 0 ? at + MAX_SUBJECT + 1 : words.size();
    for (var verb = predicates.nextSetBit(at + 1);
        verb >= 0 && verb < limit;
        verb = predicates.nextSetBit(verb + 1)) {
      if (isHardBreak(verb)) {
        return null;
      }
      var hedge = claim < 0 ? ofSubject(at, verb, chained) : ofClaim(at, claim, verb);
      if (hedge != null) {
        return hedge;
      }
    }
    return null;
  }

  /** Whether word {@code at} opens a predicate, or is a hard break no subject reaches across. */
  private boolean opensPredicate(int at) {
    return isHardBreak(at)
        || is(Role.COPULA, at)
        || is(Role.TREATED, at)
        || is(Role.UNCONFIRMED, at)
        || is(Role.UNSHOWN, at);
  }

  /** Where the claim that is the subject at {@code at} is named in full; -1 when none is. */
  private int claimEnd(int at) {
    var claim = lexicon.end(Role.CLAIM, words, at);
    if (claim > 0) {
      return claim;
    }
    return namesSource ? lexicon.end(Role.OPEN_CLAIM, words, at) : -1;
  }

  /** The predicate at {@code verb} on the claim at {@code at}, named up to {@code claim}. */
  private Hedge ofClaim(int at, int claim, int verb) {
    if (is(Role.CLAIM, at) && claim != verb && !is(Role.CLAIM_LINK, claim)) {
      return null;
    }
    var intent = lexicon.end(Role.INTENT, words, verb + 1);
    if (intent > 0 && endsClause(intent)) {
      return new Hedge(intent, true);
    }
    var end = unbacked(verb);
    if (end < 0 || is(Role.RELATIVE, verb - 1)) {
      return null;
    }
    var evidence = evidence(end);
    if (evidence != null) {
      return new Hedge(evidence.end(), true);
    }
    if (joinsClauses(claim, verb)) {
      return null;
    }
    if (endsClause(end)) {
      return new Hedge(end, false);
    }
    var complement = claim != verb && is(Role.BY, end) ? complementEnd(end + 1) : -1;
    return complement < 0 ? null : new Hedge(complement, true);
  }

  /** Whether a comma and a joining word part the words from {@code from} to {@code to}. */
  private boolean joinsClauses(int from, int to) {
    for (var at = from; at < to; at++) {
      if (is(at, ",") && is(Role.JOINER, at + 1)) {
        return true;
      }
    }
    return false;
  }

  /** Where the plain words naming what does not confirm a claim end; -1 when they hold a verb. */
  private int complementEnd(int from) {
    var end = from;
    while (!endsClause(end)) {
      if (is(Role.SUBORDINATE, end) || end - from == MAX_COMPLEMENT) {
        return -1;
      }
      end++;
    }
    return end;
  }

  /** The predicate at {@code verb} on the short subject at {@code at}. */
  private Hedge ofSubject(int at, int verb, boolean chained) {
    if (!isShortSubject(at, verb)) {
      return null;
    }
    var intent = lexicon.end(Role.INTENT, words, verb + 1);
    if (intent > 0) {
      return endsClause(intent) && holds(Role.ONLY, verb, intent) ? new Hedge(intent, true) : null;
    }
    var pointsBack =
        namesSource && (is(Role.ANAPHOR, at) || (verb - at > 2 && is(Role.ANAPHOR, verb - 1)));
    var sourced = namesSource || holds(Role.OWNER, at, verb);
    var claimed = holds(Role.DESCRIBED, at, verb) || (sourced && holds(Role.CLAIMED, at, verb));
    var tied = pointsBack || claimed;
    var as = lexicon.end(Role.TREATED, words, verb);
    if (is(Role.AS, as)) {
      return tied || is(Role.INTENT, as + 1) ? treatedAs(as + 1) : null;
    }
    var end = unbacked(verb);
    var evidence = end < 0 ? null : evidence(end);
    if (evidence != null) {
      return tied || (evidence.files() && (evidence.by() || sourced))
          ? new Hedge(evidence.end(), true)
          : null;
    }
    var claim = claimed || (namesSource && standsForClaim(at, verb, chained));
    return claim && is(Role.UNCONFIRMED, verb) && endsClause(end) ? new Hedge(end, false) : null;
  }

  /** Where the predicate at {@code at} saying its subject is unconfirmed or not shown ends. */
  private int unbacked(int at) {
    return Math.max(lexicon.end(Role.UNCONFIRMED, words, at), lexicon.end(Role.UNSHOWN, words, at));
  }

  /**
   * Whether the short subject stands for a claim the sentence reports, not for something of the
   * author's product that can be unconfirmed too, such as a booking: "this", "those claims", or
   * "it" when the predicate is one no booking takes.
   */
  private boolean standsForClaim(int at, int verb, boolean chained) {
    var alone = verb == at + 1;
    return is(Role.ANAPHOR, at)
        ? alone || chained || holds(Role.CLAIM_NOUN, at, verb)
        : alone && is(Role.UNCONFIRMABLE, verb);
  }

  /**
   * Whether the words from {@code at} to {@code verb} are one short noun phrase or a pronoun. An
   * article after anything but a preposition is another noun's: "the screen reports a claim".
   */
  private boolean isShortSubject(int at, int verb) {
    if (verb == at + 1) {
      return is(Role.PRONOUN, at);
    }
    if (!is(Role.DETERMINER, at)) {
      return false;
    }
    for (var next = at + 1; next < verb; next++) {
      var ledTo = is(Role.PREPOSITION, next - 1);
      if (isBreak(next)
          || is(next, ")")
          || (!ledTo && (is(Role.SUBORDINATE, next) || is(Role.ARTICLE, next)))) {
        return false;
      }
    }
    return true;
  }

  /** What the claim is not shown by, read at {@code at}; {@code null} when it is not the diff's. */
  private Evidence evidence(int at) {
    var by = lexicon.end(Role.BY, words, at);
    var from = by > 0 ? by : lexicon.end(Role.IN, words, at);
    if (from < 0) {
      return null;
    }
    var files = lexicon.end(Role.FILES, words, from);
    var end = files > 0 ? files : lexicon.end(Role.CODE, words, from);
    if (end < 0) {
      return null;
    }
    end = Math.max(end, lexicon.end(Role.PLACE, words, end));
    return endsClause(end) ? new Evidence(end, files > 0, by > 0) : null;
  }

  // Words.

  private int afterOpeners(int at) {
    var next = at;
    while (is(Role.OPENER, next)) {
      next = lexicon.end(Role.OPENER, words, next);
    }
    return next;
  }

  /** Whether word {@code at} parts the clause after it from the one before. */
  private boolean opensClause(int at) {
    return (isBreak(at) && !is(at, ":")) || is(Role.CONTRAST, at);
  }

  /** Whether the clause ends at word {@code at}. */
  private boolean endsClause(int at) {
    return at >= words.size()
        || isBreak(at)
        || is(at, ")")
        || is(Role.JOINER, at)
        || is(Role.SEE, at);
  }

  private boolean isBreak(int at) {
    return is(at, ",") || is(at, "(") || isHardBreak(at);
  }

  private boolean isHardBreak(int at) {
    return is(at, ";") || is(at, ":") || is(at, PlainWords.DASH);
  }

  private boolean holds(Role role, int from, int to) {
    for (var at = from; at < to; at++) {
      if (is(role, at)) {
        return true;
      }
    }
    return false;
  }

  private boolean is(int at, String word) {
    return at < words.size() && words.word(at).equals(word);
  }

  private boolean is(Role role, int at) {
    return lexicon.end(role, words, at) > 0;
  }
}
