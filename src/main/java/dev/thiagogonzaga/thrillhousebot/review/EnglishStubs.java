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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The English facts that are a stub once the claim after them is cut (#1862): a subject and a verb
 * with no object ("It explains", "This PR now implements"), or a clause that ends on the antecedent
 * of the "as" or "like" that was cut ("It implements the fee the same way"). {@link
 * PurposeConformity} posts neither.
 *
 * <p>Whether a verb needs an object cannot be told without a parser, so a bare verb is a stub only
 * after a subject that names the change itself ("it", "they", "this PR", "the change"), or after no
 * subject at all. "The endpoint paginates" says what the code does and stands, and so does a verb
 * with any word after it ("It retries twice", "It is idempotent").
 */
final class EnglishStubs {

  private static final Set<String> PRONOUNS =
      Set.of("it", "they", "this", "these", "we", "it'll", "they'll", "we'll");

  /** The noun phrases, determiner included, that name the change itself. */
  private static final Set<String> CHANGE_SUBJECTS = changeSubjects();

  /** The most words a subject of {@link #CHANGE_SUBJECTS} has: "this pull request". */
  private static final int LONGEST_SUBJECT = 3;

  /** What may stand between the subject and its verb, beside the adverbs in "-ly". */
  private static final Set<String> MODIFIERS =
      Set.of(
          "now",
          "also",
          "then",
          "just",
          "only",
          "even",
          "still",
          "always",
          "already",
          "both",
          "thus",
          "overall",
          "yet",
          "not",
          "never",
          "no",
          "longer",
          "will",
          "can",
          "could",
          "would",
          "should",
          "must",
          "may",
          "might",
          "shall",
          "cannot",
          "won't",
          "can't",
          "couldn't",
          "wouldn't",
          "shouldn't",
          "don't",
          "doesn't",
          "didn't",
          "hasn't",
          "haven't");

  /** The verbs that end like an adverb: "They apply limits" has an object. */
  private static final Set<String> VERBS_IN_LY =
      Set.of("apply", "reapply", "supply", "rely", "reply", "comply", "imply", "multiply");

  /** Auxiliaries before "not", main verbs elsewhere ("It does pagination"). */
  private static final Set<String> DO_FORMS = Set.of("do", "does", "did");

  /** Auxiliaries before a participle, main verbs elsewhere ("It has pagination"). */
  private static final Set<String> HAVE_FORMS = Set.of("has", "have", "had");

  private static final Set<String> COORDINATORS = Set.of("and", "or");

  /** A word that belongs to the cut lead: "exactly as", "just as". */
  private static final Set<String> LEAD_DEGREES =
      Set.of("exactly", "just", "precisely", "much", "always", "simply");

  private static final Set<String> COMPARISON_NOUNS = Set.of("way", "ways", "manner", "fashion");

  /** What makes such a noun an antecedent; "in an idempotent way" says how by itself. */
  private static final Set<String> COMPARISON_DETERMINERS =
      Set.of("the", "a", "this", "that", "same", "similar", "exact");

  /** What may stand before the first word: a list marker or a quote. */
  private static final Pattern LEADING_MARKS = Pattern.compile("\\A[^\\p{L}\\p{N}]++");

  /** One word and its comma, which may stand before the subject when it is an adverb. */
  private static final Pattern OPENER = Pattern.compile("(?:(\\p{L}++),[\\s\\p{Zs}]*+)?+");

  private EnglishStubs() {}

  /**
   * Whether {@code facts}, with code spans read as nouns, are a stub; a comparison antecedent is
   * one only when {@code beforeLead}, the facts running straight into the cut "as" or "like". After
   * punctuation "the same way" refers to what the sentence itself said ("It treats both the same
   * way, as the issue asks").
   */
  static boolean isStub(String facts, boolean beforeLead) {
    var plain =
        ContrastMarkers.EMPHASIS
            .matcher(Normalizer.normalize(facts, Normalizer.Form.NFC).replace('’', '\''))
            .replaceAll("");
    var text = LEADING_MARKS.matcher(plain).replaceFirst("");
    var spans = GenericHeads.tailWords(text);
    if (spans.isEmpty()) {
      return false;
    }
    var words = withoutLeadDegree(spans.stream().map(s -> GenericHeads.word(text, s)).toList());
    return (beforeLead && endsOnAntecedent(words))
        || (opensSentence(text.substring(0, spans.getFirst()[0])) && isBareClause(words));
  }

  private static List<String> withoutLeadDegree(List<String> words) {
    var last = words.size() - 1;
    return last > 0 && LEAD_DEGREES.contains(words.get(last)) ? words.subList(0, last) : words;
  }

  /** Whether nothing but an {@link #OPENER} stands in {@code prefix}, before the words read. */
  private static boolean opensSentence(String prefix) {
    var opener = OPENER.matcher(prefix);
    return opener.matches()
        && (opener.group(1) == null || isAdverb(opener.group(1).toLowerCase(Locale.ROOT)));
  }

  /** Whether {@code words} end on "similarly" or on "the same way" and the like. */
  private static boolean endsOnAntecedent(List<String> words) {
    var n = words.size();
    if ("similarly".equals(words.getLast())) {
      return true;
    }
    return n > 1
        && COMPARISON_NOUNS.contains(words.getLast())
        && COMPARISON_DETERMINERS.contains(words.get(n - 2))
        && !(n > 2 && "all".equals(words.get(n - 3)));
  }

  /** Whether {@code words} are a subject, or none, and verbs with nothing after them. */
  private static boolean isBareClause(List<String> words) {
    var n = words.size();
    var at = verbFrom(words, subjectEnd(words)) + 1;
    while (at < n - 1 && COORDINATORS.contains(words.get(at))) {
      at = verbFrom(words, at + 1) + 1;
    }
    return at == n;
  }

  /** How many words the subject naming the change takes; 0 when {@code words} open with none. */
  private static int subjectEnd(List<String> words) {
    for (int length = Math.min(LONGEST_SUBJECT, words.size()); length > 1; length--) {
      if (CHANGE_SUBJECTS.contains(String.join(" ", words.subList(0, length)))) {
        return length;
      }
    }
    return PRONOUNS.contains(words.getFirst()) ? 1 : 0;
  }

  /** Where the verb after {@code from} stands: past its modifiers, the last word at most. */
  private static int verbFrom(List<String> words, int from) {
    var at = from;
    while (at < words.size() - 1 && isModifier(words, at)) {
      at++;
    }
    return at;
  }

  private static boolean isModifier(List<String> words, int at) {
    var word = words.get(at);
    return isAdverb(word)
        || (DO_FORMS.contains(word) && "not".equals(words.get(at + 1)))
        || (HAVE_FORMS.contains(word) && isParticiple(words.getLast()));
  }

  /** Whether {@code word} ends like a participle, unlike "seed". */
  private static boolean isParticiple(String word) {
    return word.endsWith("ed") && !word.endsWith("eed");
  }

  private static boolean isAdverb(String word) {
    return MODIFIERS.contains(word) || (word.endsWith("ly") && !VERBS_IN_LY.contains(word));
  }

  private static Set<String> changeSubjects() {
    var subjects = new HashSet<String>();
    addSubjects(
        subjects,
        List.of("this", "the", "that"),
        List.of(
            "pr",
            "pull request",
            "change",
            "change set",
            "changeset",
            "commit",
            "patch",
            "branch",
            "diff",
            "update",
            "implementation",
            "work",
            "code",
            "fix"));
    addSubjects(
        subjects,
        List.of("these", "the", "those"),
        List.of("changes", "commits", "updates", "patches", "fixes"));
    return Set.copyOf(subjects);
  }

  private static void addSubjects(
      Set<String> subjects, List<String> determiners, List<String> nouns) {
    for (var determiner : determiners) {
      nouns.forEach(noun -> subjects.add(determiner + " " + noun));
    }
  }
}
