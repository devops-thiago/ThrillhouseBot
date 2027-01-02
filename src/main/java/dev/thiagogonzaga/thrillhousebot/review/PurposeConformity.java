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

import dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage;
import dev.thiagogonzaga.thrillhousebot.review.ai.CodeSpans;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Cuts the sentence of "What this PR does" that credits the change with what the PR description,
 * the PR title or a linked issue states, while the summary it is rendered in lists a mismatch with
 * one of them (#1629). On ThrillhouseBot-test#307 the paragraph ended "… a formatted receipt line —
 * the features the PR description states" directly above a Description vs. Implementation section
 * saying the behaviour "is the inverse of the stated calculation semantics", and four open threads
 * reporting it.
 *
 * <p>The summary call was asked for a purpose consistent with the findings and told the description
 * holds the author's claims, never facts, and wrote the sentence anyway. The summary check cannot
 * reach it either: it is told a statement restating what the description says is not contradicted,
 * and {@link dev.thiagogonzaga.thrillhousebot.review.ai.SummaryStatements#cuttable} keeps a purpose
 * sentence unless the evidence is the diff (rc8 session 7451). So this screen reads the claim
 * itself, with no extra call: it runs when the rendered summary lists a Description vs.
 * Implementation entry or an unmet linked-issue line, which are known only once the section's
 * entries are computed ({@link PrSummaryGenerator#generate}).
 *
 * <p>What is read, and what is not:
 *
 * <ul>
 *   <li><b>Only a claim that closes its sentence is judged.</b> A source and a verb of stating
 *       together ("the features the PR description states", "as the description describes", "as
 *       issue #N asks", "as described in the PR body") are a conformity claim when nothing but
 *       closing punctuation follows them. A sentence that goes on after such a verb reports what a
 *       source says ("The PR description states that the endpoint returns 400") and is kept, and so
 *       is a claim that sits inside its sentence, since cutting it would either break the sentence
 *       or drop the facts that follow it.
 *   <li><b>A claim is never read against the behaviour.</b> The sentence's own facts are not
 *       judged, and nothing here reads the findings: a finding about one case still cannot cut the
 *       statement of what the change does (rc8).
 *   <li><b>Naming a source is not claiming it is met.</b> "Adds the waitlist from issue
 *       ThrillhouseBot-test#289" holds no verb of stating after the source, so it stays whatever
 *       the section lists. So does a relative clause that restricts a concrete noun ("Adds the
 *       endpoints the issue requires"), which states what the change does; a free-relative object
 *       ("It implements what the PR description states") is the claim instead and is cut, and so is
 *       a relative clause on a generic head from a closed list ("the features", "the requirements",
 *       "the behaviour", "the changes", "the functionality", Portuguese "os recursos", "os
 *       requisitos", "o comportamento", "as mudanças", "as alterações", "as funcionalidades"),
 *       which restricts nothing (#1845).
 *   <li><b>A negated claim stays.</b> "It does not implement the features the PR description
 *       states" is true, and a negation that governs the claim leaves the sentence alone. A
 *       prepositional {@code without} or {@code instead of} does so only in the same clause. So
 *       does a claim the sentence softens itself, with "almost", "nearly", "practically",
 *       "virtually", "mostly", "largely", "partly", "partially", "in part", "for the most part",
 *       "quase", "praticamente", "virtualmente", "majoritariamente", "parcialmente", "em parte",
 *       "em grande parte", "na maior parte" or "em sua maior parte" right before its "as", "like",
 *       "como" or "conforme" ("almost as the issue asks", "quase exatamente como a issue pede"), or
 *       before one "always" or "sempre" there. A softener of anything else keeps nothing, nor does
 *       one after any free relative or generic-head phrase, softened or negated included ("almost
 *       everything the issue requires, mostly as described in the PR body") (#1864).
 *   <li><b>A stated difference stays.</b> A contrast marker from a closed list ("differs from",
 *       "contradicts", "the opposite of", "difere de", "contradiz") keeps the sentence when nothing
 *       before it in its clause denies it and the claim is its direct object ({@link
 *       ContrastMarkers}). In every other case it changes nothing: "different from the old one, as
 *       the issue asks" is cut to its facts. "It fixes the code that contradicts what the issue
 *       asks" stays, like "It fixes the endpoint that does not return what the issue asks". Known
 *       limit: "does not differ from what the PR description states" claims conformity but stays
 *       too, since its "not" is read as a negation of the claim (#1843).
 *   <li><b>Punctuation and words inside a code span are code.</b> A comma or dash in a span such as
 *       {@code `A,B`} never opens the claim's clause, and a word such as {@code in} cannot make the
 *       facts before the claim dangle.
 * </ul>
 *
 * <p>A claim that closes its sentence is cut at clause level when the facts before the dash, comma,
 * semicolon, colon, parenthesis or "as" that opens its clause stand on their own: they are kept and
 * the sentence ends as it did. A restrictive relative clause keeps its concrete noun phrase after
 * connectors such as {@code such as}, {@code as well as}, {@code including}, {@code except}, {@code
 * besides} and {@code like}, even when the example noun has no article; a source-relative claim
 * inside those facts does not invalidate them. With {@code review.language: pt-BR}, common
 * Portuguese active and passive source claims and free-relative forms are screened too, while a
 * sentence that merely reports what a source says is kept. There "como" and "conforme" open the
 * claim's clause like "as" when they lead straight into it ("conforme pedido na issue #N", "como a
 * descrição do PR descreve", "como pede a issue #N", also after "tal", "bem", "assim", "exatamente"
 * or "justamente"), and only then, so "como parâmetro" and "conforme o RFC 7231" open nothing and
 * the article "as" is no clause break. After a verb of explaining or showing ("explica", "mostra",
 * "documenta", "detalha", "ilustra", "demonstra", "descreve"), "como", paired or not ("exatamente
 * como"), asks how and leads into nothing. A negation anywhere in the clause before the lead keeps
 * the sentence, even across an "e" or "mas" that coordinates a second verb, since keeping a claim
 * is safer than posting a denial the author never wrote; so does a denier anywhere before an
 * English "as" or "like" claim. {@link EnglishStubs} settles what an English cut may post (#1862).
 * A cut that would leave a lone word, "para" and one of a closed list of infinitives ("para
 * explicar", "para cobrir"), or a preposition contraction and "forma", "jeito", "modo" or "maneira"
 * running straight into the cut "como" ("na forma como", "desse jeito como", "da mesma forma como")
 * drops the sentence instead; after a bare article the noun is a direct object and stands
 * ("Implementa o modo"). A partitive before a generic head claims nothing whole and stays ("none
 * of", "two of", "the majority of", "nearly all of the features"), unless its quantifier covers the
 * whole list ("all of", "each of", "both of", "every one of", "the rest of") with no "not",
 * "nearly" or "almost" before it; the same softeners, and Portuguese "quase", "nem" and "não",
 * before "all", "todos" or "todas" keep the sentence too. Free-relative claims such as "what was
 * asked in issue #N" and "everything the issue requires" are cut. A capitalized one-letter label
 * such as "module A" is not a dangling article. Bare {@code body}, {@code title} and {@code
 * description} name a source only immediately after {@code the} or {@code its}; otherwise the
 * source needs PR or issue context. Facts holding an unclosed parenthesis do not stand on their
 * own, so the sentence goes. When a whole numbered list item goes, its list number (including any
 * blockquote markers before it) goes with it so no bare list number is posted; an item with text
 * left keeps its number, and inside a paragraph only a non-empty list item starting with {@code 1}
 * can begin a list (CommonMark), so a wrapped numeral such as {@code 25.} stays prose (#1886). When
 * the first sentence goes, "What this PR does" opens with a lead computed from the changed files
 * ({@link PurposeLead}), also when no sentence is left (#1844). Nothing else in the summary is
 * touched: findings, gaps and file summaries are carried through as they were.
 */
final class PurposeConformity {

  private static final String SPACE_CLASS = "[\\s\\p{Zs}]";
  static final String SPACE = SPACE_CLASS + "++";

  /** The pull request's own text a claim may credit, with an optional possessive. */
  private static final String PR_SOURCE =
      "(?:pr|pull" + SPACE + "request)(?:['’]s)?" + SPACE + "(?:description|body|title)";

  /** A linked issue, with its number or key when the claim writes one. */
  private static final String ISSUE_SOURCE =
      "(?:linked" + SPACE + ")?issue(?:" + SPACE + "[\\w./-]*+#?\\d{1,7})?";

  /** The acceptance criteria a linked issue lists. */
  private static final String CRITERIA_SOURCE = "acceptance" + SPACE + "criteri(?:a|on)";

  /** A source named on its own, with its article: "the description", "its title", "the body". */
  private static final String PLAIN_SOURCE = "(?:the|its)" + SPACE + "(?:description|body|title)";

  /** One source, with the article a claim may write before it. */
  private static final String SOURCE =
      "(?:(?:(?:the|its)"
          + SPACE
          + ")?(?:"
          + PR_SOURCE
          + "|"
          + ISSUE_SOURCE
          + "|"
          + CRITERIA_SOURCE
          + ")|"
          + PLAIN_SOURCE
          + ")";

  /** Two or more sources joined by "and": "the title and linked issue ThrillhouseBot-test#283". */
  private static final String SOURCES = SOURCE + "(?:" + SPACE + "and" + SPACE + SOURCE + ")*+";

  private static final int PORTUGUESE_PATTERN_FLAGS =
      Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.CANON_EQ;

  /** Portuguese sources named in a summary claim. */
  private static final String PORTUGUESE_DESCRIPTION_SOURCE =
      "(?:[ao]s?"
          + SPACE
          + ")?(?:descrição|corpo|título)"
          + "(?:"
          + SPACE
          + "d[aeo]"
          + SPACE
          + "(?:pr|pull"
          + SPACE
          + "request))?";

  private static final String PORTUGUESE_ISSUE_SOURCE =
      "(?:(?:n[oa]s?|[ao]s?)"
          + SPACE
          + ")?(?:linked"
          + SPACE
          + ")?(?:issue|problema|questão|ticket)"
          + "(?:"
          + SPACE
          + "#?\\d{1,7})?";
  private static final String PORTUGUESE_CRITERIA_SOURCE =
      "(?:[oa]s" + SPACE + ")?critério(?:s)?" + SPACE + "de" + SPACE + "aceitação";
  private static final String PORTUGUESE_SOURCE =
      "(?:"
          + PORTUGUESE_DESCRIPTION_SOURCE
          + "|"
          + PORTUGUESE_ISSUE_SOURCE
          + "|"
          + PORTUGUESE_CRITERIA_SOURCE
          + ")";
  private static final String PORTUGUESE_SOURCES =
      PORTUGUESE_SOURCE + "(?:" + SPACE + "e" + SPACE + PORTUGUESE_SOURCE + ")*+";

  /** English source verbs, divided into bounded groups for the regex engine and analyzer. */
  private static final List<String> ENGLISH_VERBS =
      List.of(
          "(?:state[sd]?|says?|said|describes?|asks?(?:"
              + SPACE
              + "for)?|asked(?:"
              + SPACE
              + "for)?|requires?|required|specif(?:ies|y|ied)|requests?|requested)",
          "(?:promises?|promised|lists?|listed|outlines?|outlined|calls?"
              + SPACE
              + "for|called"
              + SPACE
              + "for|expects?|expected|wants?|wanted|demands?|demanded|claims?|claimed)");

  private static final List<Pattern> ACTIVE_PATTERNS =
      activePatterns(SOURCES, ENGLISH_VERBS, Pattern.CASE_INSENSITIVE);

  /** Portuguese source verbs, grouped so each source/verb pattern stays simple. */
  private static final List<String> PORTUGUESE_VERBS =
      List.of(
          "(?:afirma(?:m|ou|ram)?|diz(?:em)?|disse(?:ram)?|descreve(?:m|u|ram)?)",
          "(?:pede(?:m|iu|iram)?|solicita(?:m|ou|ram)?|requer(?:em|eu|eram)?)",
          "(?:exige(?:m|iu|iram)?|especifica(?:m|ou|aram)?|promete(?:m|u|ram)?)",
          "(?:lista(?:m|ou|aram)?|declara(?:m|ou|aram)?|alega(?:m|ou|aram)?)",
          "(?:espera(?:m|ou|aram)?|demanda(?:m|ou|aram)?)");

  private static final List<Pattern> PORTUGUESE_ACTIVE_PATTERNS =
      activePatterns(PORTUGUESE_SOURCES, PORTUGUESE_VERBS, PORTUGUESE_PATTERN_FLAGS);

  /**
   * A Portuguese claim with its verb before the source, "como pede a issue": read only after the
   * "como" or "conforme" that leads into it, since without one the source may be the verb's object
   * ("um teste que descreve a issue").
   */
  private static final List<Pattern> PORTUGUESE_LEAD_VERB_PATTERNS =
      leadVerbPatterns(PORTUGUESE_SOURCES, PORTUGUESE_VERBS, PORTUGUESE_PATTERN_FLAGS);

  private static final List<String> ENGLISH_PARTICIPLES =
      List.of(
          "(?:said|described|stated|specified|required|requested|asked(?:" + SPACE + "for)?)",
          "(?:expected|wanted|demanded|outlined|listed|promised|called" + SPACE + "for|claimed)");
  private static final List<Pattern> PASSIVE_PATTERNS =
      passivePatterns(SOURCES, ENGLISH_PARTICIPLES, "as", "(?:in|by)", Pattern.CASE_INSENSITIVE);

  private static final List<String> PORTUGUESE_PARTICIPLES =
      List.of(
          "(?:afirmad[oa]s?|descrit[oa]s?|pedid[oa]s?|solicitad[oa]s?)",
          "(?:exigid[oa]s?|requerid[oa]s?|especificad[oa]s?|prometid[oa]s?|listad[oa]s?|declarad[oa]s?|alegad[oa]s?)");
  private static final List<Pattern> PORTUGUESE_PASSIVE_PATTERNS =
      passivePatterns(
          PORTUGUESE_SOURCES,
          PORTUGUESE_PARTICIPLES,
          "(?:conforme|como)",
          "(?:em|na|no|pela|pelo)",
          PORTUGUESE_PATTERN_FLAGS);

  private static final List<Pattern> FREE_RELATIVE_PASSIVE_PATTERNS =
      freeRelativePassivePatterns(
          List.of("(?:what|whatever|whichever|everything)(?:" + SPACE + "that)?"),
          ENGLISH_PARTICIPLES,
          "(?:is|was|were|has" + SPACE + "been|have" + SPACE + "been|had" + SPACE + "been)?",
          "(?:in|by)",
          SOURCES,
          Pattern.CASE_INSENSITIVE);

  private static final List<Pattern> PORTUGUESE_FREE_RELATIVE_PASSIVE_PATTERNS =
      freeRelativePassivePatterns(
          List.of(
              "o" + SPACE + "que",
              "tudo" + SPACE + "(?:o" + SPACE + ")?que",
              "qualquer" + SPACE + "coisa" + SPACE + "que"),
          PORTUGUESE_PARTICIPLES,
          "(?:foi|foram|é|são|tem" + SPACE + "sido)?",
          "(?:em|na|no|pela|pelo)",
          PORTUGUESE_SOURCE,
          PORTUGUESE_PATTERN_FLAGS);

  /**
   * What may open the clause a claim sits in, whatever word leads into the claim: a dash (including
   * ASCII {@code --}), a comma, a semicolon, a colon, a parenthesis or "but".
   */
  private static final String OPTIONAL_SPACE = SPACE_CLASS + "*+";

  private static final String AFTER_SPACE = "(?<=" + SPACE_CLASS + ")";
  private static final List<Pattern> CLAUSE_BREAKS =
      List.of(
          Pattern.compile("[—–]" + OPTIONAL_SPACE),
          Pattern.compile(AFTER_SPACE + "--" + OPTIONAL_SPACE),
          Pattern.compile(AFTER_SPACE + "-" + SPACE),
          Pattern.compile("," + OPTIONAL_SPACE),
          Pattern.compile(";" + OPTIONAL_SPACE),
          Pattern.compile(":" + OPTIONAL_SPACE),
          Pattern.compile("\\(" + OPTIONAL_SPACE),
          Pattern.compile(AFTER_SPACE + "but" + SPACE, Pattern.CASE_INSENSITIVE));

  /** In an English review, the "as" or "like" that opens a clause anywhere before the claim. */
  private static final Pattern AS_LIKE_BREAK =
      Pattern.compile(AFTER_SPACE + "(?:as|like)" + SPACE, Pattern.CASE_INSENSITIVE);

  /** A word that leads into a claim: "as", "like", or in Portuguese "como" and "conforme". */
  private static final Pattern LEAD_WORD =
      Pattern.compile("(?:as|like|como|conforme)" + SPACE, Pattern.CASE_INSENSITIVE);

  /**
   * In a pt-BR review, the lead word standing right before the claim, with the word that may pair
   * with it ("tal como", "bem como", "exatamente como"). Only there does it open the claim's
   * clause: "como" and "conforme" have many other uses ("como parâmetro", "conforme o RFC 7231"),
   * and "as" is also the Portuguese article ("as rotas que a issue exige").
   */
  private static final Pattern PORTUGUESE_LEAD =
      Pattern.compile(
          "(?<![\\p{L}\\p{N}_])(?:(?:tal|bem|assim|exatamente|justamente)"
              + SPACE
              + ")?(?:as|like|como|conforme)"
              + SPACE
              + "\\z",
          Pattern.CASE_INSENSITIVE);

  /** What may follow a claim that closes its sentence: closing punctuation and markup only. */
  private static final Pattern CLOSING = Pattern.compile("[\\s\\p{Zs}\"'”’)\\]*_`.!?]*+");

  /**
   * A free-relative object the claim completes: "what the description states" is a claim about the
   * whole of what the source says, so the sentence goes when its facts cannot be cut away from it.
   */
  private static final Pattern FREE_RELATIVE =
      Pattern.compile(
          "(?i)\\b(?:what|whatever|whichever|everything)"
              + "(?:"
              + SPACE
              + "(?:the|its))?[\\s\\p{Zs}]*+\\z");

  private static final Pattern PORTUGUESE_FREE_RELATIVE =
      Pattern.compile(
          "\\b(?:o"
              + SPACE
              + "que|tudo"
              + SPACE
              + "(?:o"
              + SPACE
              + ")?que|qualquer"
              + SPACE
              + "coisa"
              + SPACE
              + "que)[\\s\\p{Zs}]*+\\z",
          PORTUGUESE_PATTERN_FLAGS);

  /**
   * The generic heads a restrictive relative claim closes: "the features the PR description states"
   * restricts nothing, so it claims the change delivers what the source states, as a free relative
   * does (#1845). A closed list of determiner and noun, so a concrete noun ("the endpoints", "the
   * billing features", "the change") keeps the rule for restrictive relatives.
   */
  static final GenericHeads GENERIC_HEADS =
      new GenericHeads(
          Set.of(
              "the features",
              "the requirements",
              "the behaviour",
              "the behavior",
              "the changes",
              "the functionality"),
          Set.of("all"),
          Set.of("of"),
          Set.of("that", "which"),
          Set.of("not", "nearly", "almost"));

  /** The Portuguese generic heads, read in NFC-normalised text. */
  static final GenericHeads PORTUGUESE_GENERIC_HEADS =
      new GenericHeads(
          Set.of(
              "os recursos",
              "os requisitos",
              "o comportamento",
              "as mudanças",
              "as alterações",
              "as funcionalidades"),
          Set.of("todos", "todas"),
          Set.of(),
          Set.of("que"),
          Set.of("quase", "nem", "não"));

  /**
   * A softener right before the lead word of a claim, its paired word included, or before one
   * "always" or "sempre" there: "almost as the issue asks", "quase sempre como a issue pede" admit
   * a partial match (#1864). A closed list: the softeners of the generic heads and the
   * partial-match adverbials that count only here. Emphasis markup may stand right around it
   * ("**almost** as"). A single hyphen before it makes it part of a compound ("built-in part"),
   * while a dash, "--" included, does not.
   */
  private static final Pattern SOFTENED_LEAD =
      Pattern.compile(
          "(?<![\\p{L}\\p{N}_]|(?<!-)-)[*_]{0,3}+(?:"
              + Stream.of(
                      GENERIC_HEADS.softeners(),
                      PORTUGUESE_GENERIC_HEADS.softeners(),
                      Set.of(
                          "practically|virtually|mostly|largely|partly|partially",
                          "praticamente|virtualmente|majoritariamente|parcialmente|em parte",
                          "in part|for the most part|em grande parte|na maior parte|em sua maior parte"))
                  .flatMap(Set::stream)
                  .collect(Collectors.joining("|"))
                  .replace(" ", SPACE)
              + ")[*_]{0,3}+"
              + SPACE
              + "(?:(?:always|sempre)"
              + SPACE
              + ")?(?:exactly"
              + SPACE
              + ")?"
              + PORTUGUESE_LEAD.pattern(),
          Pattern.CASE_INSENSITIVE);

  /**
   * The verbs of explaining or showing after which "como" asks how ("Explica como a issue pede")
   * and leads into no claim: "explicar", "mostrar", "documentar", "detalhar", "ilustrar",
   * "demonstrar" and "descrever", each in its third person, infinitive and gerund.
   */
  private static final Set<String> PORTUGUESE_EXPLAINING_VERBS =
      Stream.concat(
              Stream.of("explic", "mostr", "document", "detalh", "ilustr", "demonstr")
                  .flatMap(stem -> Stream.of("a", "am", "ar", "ando").map(stem::concat)),
              Stream.of("descreve", "descrevem", "descrever", "descrevendo"))
          .collect(Collectors.toUnmodifiableSet());

  /** The nouns a Portuguese comparison names before its "como": "da mesma forma como". */
  private static final Set<String> PORTUGUESE_COMPARISON_NOUNS =
      Set.of("forma", "jeito", "modo", "maneira");

  /**
   * The preposition contractions before such a noun that make it the antecedent of the cut "como"
   * ("na forma como", "pela forma como", "desta forma como", "da mesma forma como"). A bare article
   * or demonstrative makes it a direct object ("Implementa o modo", "Usa essa forma"), which
   * stands, and so does "de outra forma".
   */
  private static final Set<String> PORTUGUESE_COMPARISON_CONTRACTIONS =
      Set.of(
          "na", "no", "nas", "nos", "pela", "pelo", "pelas", "pelos", "da", "do", "das", "dos",
          "de", "à", "ao", "desse", "dessa", "deste", "desta", "nesse", "nessa", "neste", "nesta");

  /** "mesma" or "mesmo", an antecedent only after a contraction: "da mesma forma". */
  private static final Set<String> PORTUGUESE_SAME = Set.of("mesma", "mesmo");

  /**
   * The infinitives of a purpose ("para explicar", "para cobrir") that leave facts with no object
   * once the "como" after them is cut. A closed list: "para exportar" or "para Docker" stand.
   */
  private static final Set<String> PORTUGUESE_DANGLING_INFINITIVES =
      Set.of(
          "explicar",
          "mostrar",
          "documentar",
          "detalhar",
          "ilustrar",
          "demonstrar",
          "descrever",
          "cobrir");

  /** A "como", paired or not, that opens the cut clause: "como", "exatamente como". */
  private static final Pattern PORTUGUESE_COMO_LEAD =
      Pattern.compile(
          "(?:(?:tal|bem|assim|exatamente|justamente)" + SPACE + ")?como\\b",
          Pattern.CASE_INSENSITIVE);

  private static final Pattern PORTUGUESE_TUDO_PREFIX =
      Pattern.compile("(?i)\\btudo" + SPACE + "\\z");

  private static final Pattern PHRASE_WORD = Pattern.compile("[\\p{L}\\p{N}'’-]+");
  private static final Pattern PHRASE_WORDS =
      Pattern.compile("[\\p{L}\\p{N}'’-]++(?:" + SPACE + "[\\p{L}\\p{N}'’-]++)*+");
  private static final Set<String> RESTRICTIVE_CONNECTORS =
      Set.of(
          "and",
          "or",
          "plus",
          "in",
          "on",
          "for",
          "to",
          "with",
          "as",
          "including",
          "except",
          "besides",
          "like");
  private static final Set<String> ARTICLES =
      Set.of("a", "an", "the", "this", "that", "these", "those");
  private static final String PHRASE_CHARS = "[\\p{L}\\p{N}'’-]";
  private static final String ARTICLE =
      "(?:" + String.join("|", ARTICLES) + ")(?!" + PHRASE_CHARS + ")";

  /**
   * An article, then words separated by spaces only, the last of which is not itself an article,
   * and nothing after them: the shape of a concrete noun phrase that ends the text. The words are
   * one character class, not a repeated group, so a phrase of thousands of words cannot overflow
   * the regex stack.
   */
  private static final Pattern ENDS_WITH_NOUN_PHRASE =
      Pattern.compile(
          "(?i)(?<![\\p{L}\\p{N}_'’-])"
              + ARTICLE
              + SPACE
              + "[\\p{L}\\p{N}'’\\s\\p{Zs}-]*(?<!"
              + PHRASE_CHARS
              + ")(?!"
              + ARTICLE
              + ")"
              + PHRASE_CHARS
              + "++"
              + OPTIONAL_SPACE
              + "\\z");

  /** Punctuation the facts before a claim may end with, which the cut leaves out. */
  private static final Pattern TRAILING_BREAK = Pattern.compile("[,;:—–\\s\\p{Zs}-]++\\z");

  /** A letter, without which the text before a claim states nothing. */
  private static final Pattern LETTER = Pattern.compile("\\p{L}");

  private static final Pattern FINAL_WORD = Pattern.compile("\\b([\\p{L}]+)\\W*+\\z");
  private static final Set<String> DANGLING_WORDS =
      Set.of(
          "and",
          "or",
          "but",
          "nor",
          "not",
          "that",
          "what",
          "whatever",
          "whichever",
          "everything",
          "which",
          "who",
          "whom",
          "whose",
          "plus",
          "including",
          "except",
          "besides",
          "with",
          "as",
          "such",
          "than",
          "to",
          "of",
          "for",
          "in",
          "on",
          "at",
          "by",
          "from",
          "the",
          "a",
          "an",
          "que");

  /** A negation, which governs the claim in its clause and makes the sentence true. */
  private static final Pattern NEGATION =
      Pattern.compile("(?i)\\b(?:not|cannot|never|nor|neither|no" + SPACE + "longer)\\b|n['’]t\\b");

  /**
   * The Portuguese negations and contrast markers that govern a claim in their clause, as whole
   * words. The clause is NFC-normalised before matching, so the accented words are quoted in their
   * precomposed form. {@link Pattern#CANON_EQ} must stay off: it lets a negation match inside a
   * longer word ("sem" in "processem", "não" in "anão") because the lookbehind stops holding.
   */
  private static final Pattern PORTUGUESE_NEGATION =
      Pattern.compile(
          "(?<![\\p{L}\\p{N}_])(?:"
              + Pattern.quote("não")
              + "|nunca|jamais|nem|sem|em"
              + SPACE
              + "vez"
              + SPACE
              + "d[eao]|ao"
              + SPACE
              + Pattern.quote("contrário")
              + SPACE
              + "d[eao]|diferente"
              + SPACE
              + "d[eao])(?![\\p{L}\\p{N}_])",
          Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

  /** A negation as it stands directly before the words it negates, "n't" inside its verb. */
  private static final String NEGATION_WORD =
      "(?:\\b(?:not|cannot|never|nor|neither|no" + SPACE + "longer)|n['’]t)";

  /**
   * A degree word between a negation and what it negates, of which at most two are read: "not
   * just", "not even remotely", "not so much". A closed list plus the "-ly" adverbs, because any
   * other word there is a predicate of its own ("not arbitrary as described" negates "arbitrary",
   * not the claim). "so", "very", "too" and "that" count only in front of "much", since on their
   * own they lead to such a predicate ("not so arbitrary as described").
   */
  private static final String NEGATION_DEGREE =
      "(?:"
          + SPACE
          + "(?:[\\p{L}]+ly|quite|always|just|even|(?:(?:so|very|too|that)"
          + SPACE
          + ")?much|only|yet|altogether|at"
          + SPACE
          + "all))";

  private static final Pattern AS_LEAD_NEGATION =
      Pattern.compile("(?i)" + NEGATION_WORD + NEGATION_DEGREE + "{0,2}+\\b");

  /**
   * Facts that end on a negation and its degree words, which negated the claim that was cut: "It
   * implements the fee, not just". A negation alone is left to {@link #DANGLING_WORDS}.
   */
  private static final Pattern TRAILING_NEGATION =
      Pattern.compile("(?i)" + NEGATION_WORD + NEGATION_DEGREE + "{1,2}+[^\\p{L}\\p{N}]*+\\z");

  /** Prepositional and contrast markers only govern the claim in the clause where they appear. */
  private static final Pattern PREPOSITIONAL_NEGATION =
      Pattern.compile(
          "(?i)\\b(?:without|instead"
              + SPACE
              + "of|unlike|rather"
              + SPACE
              + "than|contrary"
              + SPACE
              + "to)\\b");

  /** Horizontal whitespace: tabs and Unicode space separators (including ASCII space). */
  private static final String HORIZONTAL_SPACE = "[\\t\\p{Zs}]";

  /** Unicode line break characters (same set as Java's {@code \R}). */
  private static final String LINE_BREAK_CHARS = "\n\r\u000B\f\u0085\u2028\u2029";

  /** One line break of any kind, a CRLF counted once. */
  private static final Pattern LINE_BREAK = Pattern.compile("\\R");

  /**
   * A numbered list marker ({@code 1.}, {@code 2)}, up to 9 digits as in Markdown and {@link
   * PurposeLead}), with optional leading blockquote markers ({@code >}), opening a sentence or a
   * line inside it, followed either by the end of the line or sentence (when empty or when the
   * sentence splitter already broke after it) or by horizontal space and text.
   */
  private static final Pattern LINE_LIST_NUMBER =
      Pattern.compile(
          "(?:^|\\R)"
              + HORIZONTAL_SPACE
              + "*+((?:>"
              + HORIZONTAL_SPACE
              + "*+)*+\\d{1,9}[.)])(?=\\z|\\R|"
              + HORIZONTAL_SPACE
              + "++(?:\\z|\\R|[^\\s\\p{Zs}]))");

  /**
   * A numbered list marker at the start of a line's content (after leading indentation and any
   * blockquote markers), followed either by the end of the trimmed line or by horizontal space and
   * text.
   */
  private static final Pattern ORDERED_ITEM =
      Pattern.compile("(\\d{1,9})[.)](?:\\z|(" + HORIZONTAL_SPACE + "++)[^\\s\\p{Zs}])");

  /** A bullet list marker at the start of a line's content. */
  private static final Pattern BULLET_ITEM = Pattern.compile("[-*+]" + HORIZONTAL_SPACE + "++");

  /** A non-paragraph Markdown block at the start of a line's content: fence, heading or table. */
  private static final Pattern NON_PARAGRAPH_BLOCK =
      Pattern.compile("(?:`{3,}+[^`]*+\\z|~~~|\\||#{1,6}(?:\\z|" + HORIZONTAL_SPACE + "))");

  /** A single line break followed by horizontal indentation: a wrapped list item's continuation. */
  private static final Pattern INDENTED_BREAK =
      Pattern.compile(HORIZONTAL_SPACE + "*+\\R" + HORIZONTAL_SPACE + "++\\z");

  /** Block context carried across lines for CommonMark's paragraph-interruption rule. */
  private enum BlockState {
    NONE,
    PARAGRAPH,
    LIST
  }

  /** Where a line's content starts after optional blockquote markers and horizontal indentation. */
  private record LinePrefix(int quoteDepth, int indent, int contentStart) {}

  /** Half-open character range {@code [start, end)} of one line in the normalized purpose text. */
  private record LineSpan(int start, int end) {}

  /** One sentence or numbered list marker and where it sits in the normalized purpose text. */
  private record Part(String text, int start, int end, boolean listNumber) {}

  /** One claim and where it sits in the sentence it was read in. */
  private record Claim(int start, int end) {}

  /**
   * A screened purpose: what is left of it, whether anything was cut, and whether its lead went.
   */
  private record Screened(String purpose, boolean cut, boolean leadCut) {}

  private PurposeConformity() {}

  /**
   * {@code summary} with the sentences of its purpose paragraph that credit the change with what
   * the PR description, the title or a linked issue states cut, when {@code refuted}: the rendered
   * summary lists a Description vs. Implementation entry or an unmet linked-issue line. The caller
   * computes that section's own entries first, over the purpose as the call wrote it, so no gap,
   * criterion line or finding changes with the cut, and renders the summary this returns, its
   * ribbon included. {@code summary} itself when nothing is cut, and {@code null} for {@code null}.
   * A lead this screen cut is replaced by one computed from {@code paths}, the changed files'
   * paths. A purpose cut whole comes back blank, so the ribbon quotes nothing, and {@link
   * PrSummaryGenerator} posts the lead in its section ({@link PurposeLead#standingAlone}).
   * Findings, gaps and file summaries are never touched.
   */
  static ReviewResponse.Summary screen(
      ReviewResponse.Summary summary, boolean refuted, List<String> paths) {
    return screen(summary, refuted, paths, ReviewLanguage.ENGLISH);
  }

  static ReviewResponse.Summary screen(
      ReviewResponse.Summary summary, boolean refuted, List<String> paths, String language) {
    if (summary == null || !refuted || isBlank(summary.prPurpose())) {
      return summary;
    }
    var screened = withoutConformity(summary.prPurpose(), language);
    if (!screened.cut()) {
      return summary;
    }
    return PurposeLead.openedFromPaths(
        PurposeLead.withPurpose(summary, screened.purpose()), screened.leadCut(), paths);
  }

  /**
   * {@code purpose} without the sentences holding a conformity claim; as it was when it has none. A
   * pt-BR review is read with its accents composed, and what a cut leaves is posted that way, so a
   * word reads the same however its accents were written (#1815).
   */
  private static Screened withoutConformity(String purpose, String language) {
    var stripped = purpose.strip();
    var text =
        ReviewLanguage.isPortuguese(language)
            ? Normalizer.normalize(stripped, Normalizer.Form.NFC)
            : stripped;
    var parts = parts(text);
    var results = new ArrayList<String>(parts.size());
    var cut = false;
    for (int at = 0; at < parts.size(); at++) {
      var part = parts.get(at);
      if (part.listNumber()) {
        results.add(part.text());
        continue;
      }
      var sentence = part.text();
      var afterListNumber = at > 0 && parts.get(at - 1).listNumber();
      var screened =
          EnglishStubs.settle(afterListNumber, sentence, screened(sentence, language), language);
      if (screened == null) {
        log("cut purpose sentence", at, parts.size());
        cut = true;
      } else if (!screened.equals(sentence)) {
        log("cut the closing clause of purpose sentence", at, parts.size());
        cut = true;
      }
      results.add(screened);
    }
    if (!cut) {
      return new Screened(purpose, false, false);
    }
    dropBareListNumbers(text, parts, results);
    if (!hasKeptSentence(parts, results)) {
      return new Screened("", true, true);
    }
    var kept = joinKept(text, parts, results);
    var leadCut = results.getFirst() == null;
    var lead = purpose.substring(0, purpose.length() - purpose.stripLeading().length());
    var tail = purpose.substring(purpose.stripTrailing().length());
    return new Screened(lead + kept + tail, true, leadCut);
  }

  /**
   * {@code sentence} without the clause that credits the change with what a source states, when
   * that clause closes the sentence and the facts before it stand on their own; {@code null} when
   * the sentence has to go; {@code sentence} itself when it holds no claim that closes it.
   */
  private static String screened(String sentence, String language) {
    var masked = withoutCodeSpans(sentence);
    var passiveStart = freeRelativePassiveStart(masked, language);
    if (passiveStart >= 0) {
      return negatesClauseBefore(masked, passiveStart, language)
              || statesDifference(sentence, masked, passiveStart, true, language)
          ? sentence
          : null;
    }
    var claim = closingClaim(masked, language);
    if (claim == null) {
      return sentence;
    }
    var clauseStart = clauseStart(masked, claim, language);
    var generic =
        hasGenericHeadClaim(masked.substring(Math.max(0, clauseStart), claim.start()), language);
    if (generic) {
      clauseStart = breakBefore(masked, claim.end());
    }
    if (claimQualified(sentence, masked, claim, clauseStart, language)) {
      return sentence;
    }
    if (clauseStart < 0) {
      return generic || hasFreeRelativeClaim(masked.substring(0, claim.start()), language)
          ? null
          : sentence;
    }
    var factsEnd = clauseStart;
    if (!generic
        && hasRestrictiveNounPhrase(sentence.substring(clauseStart, claim.start()), language)) {
      factsEnd = claim.start();
    }
    factsEnd = TRAILING_BREAK.matcher(sentence.substring(0, factsEnd)).replaceFirst("").length();
    var facts = sentence.substring(0, factsEnd);
    if (!stands(facts)
        || isFragment(facts, language, runsIntoComo(masked, factsEnd, clauseStart))
        || hasNonRestrictiveClaim(masked.substring(0, factsEnd), language)) {
      return null;
    }
    return facts + terminal(sentence.substring(claim.end()), facts);
  }

  /**
   * Where the free-relative passive claim closing {@code sentence} starts, rather than a source
   * report; {@code -1} when none closes it.
   */
  private static int freeRelativePassiveStart(String sentence, String language) {
    var start = endsInFreeRelativePassiveClaim(sentence, FREE_RELATIVE_PASSIVE_PATTERNS, language);
    if (start < 0 && ReviewLanguage.isPortuguese(language)) {
      start =
          endsInFreeRelativePassiveClaim(
              sentence, PORTUGUESE_FREE_RELATIVE_PASSIVE_PATTERNS, language);
    }
    return start;
  }

  /**
   * Where a free-relative passive pattern closes the sentence without reporting another source;
   * {@code -1} when none does.
   */
  private static int endsInFreeRelativePassiveClaim(
      String sentence, List<Pattern> patterns, String language) {
    for (var pattern : patterns) {
      var match = pattern.matcher(sentence);
      while (match.find()) {
        if (CLOSING.matcher(sentence.substring(match.end())).matches()
            && !(ReviewLanguage.isPortuguese(language)
                && PORTUGUESE_TUDO_PREFIX.matcher(sentence.substring(0, match.start())).find())
            && !sourceReportingPrefix(sentence.substring(0, match.start()), language)) {
          return match.start();
        }
      }
    }
    return -1;
  }

  /** Whether a negation governs the clause of {@code sentence} that ends at {@code end}. */
  private static boolean negatesClauseBefore(String sentence, int end, String language) {
    var clause = sentence.substring(Math.max(0, negationScopeStart(sentence, end, language)), end);
    return negates(clause, language);
  }

  /**
   * Whether the sentence says itself that {@code claim} is not met in full: a softener stands right
   * before its lead word ({@link #SOFTENED_LEAD}; a code span between them is a word) and no {@link
   * #claimsWhole whole-request claim} stands before that softener, or a negation or contrast marker
   * governs it.
   */
  private static boolean claimQualified(
      String sentence, String masked, Claim claim, int clauseStart, String language) {
    var upToLead = codeSpansAsNounTokens(sentence).substring(0, leadEnd(masked, claim));
    var softened = SOFTENED_LEAD.matcher(upToLead);
    return (softened.find() && !claimsWhole(masked.substring(0, softened.start()), language))
        || claimNegated(masked, claim, clauseStart, language)
        || statesDifference(sentence, masked, upToLead.length(), false, language);
  }

  /**
   * Whether a contrast marker ("differs from", "o oposto de") governs the claim at {@code end}
   * ({@link ContrastMarkers#govern}). Only punctuation and "but" open the clause it is read in: an
   * "as" before the marker ("as the inverse of what …") does not part it from the claim.
   */
  private static boolean statesDifference(
      String sentence, String masked, int end, boolean relativeClaim, String language) {
    var from = Math.max(0, breakBefore(masked, end));
    return ContrastMarkers.govern(
        codeSpansAsNounTokens(sentence).substring(from, end), relativeClaim, language);
  }

  /**
   * Whether {@code text} holds a claim on a free relative or generic-head phrase, whether or not
   * that phrase is softened or negated itself ("almost everything the issue requires").
   */
  private static boolean claimsWhole(String text, String language) {
    return claims(text, language).stream()
        .map(claim -> text.substring(0, claim.start()))
        .anyMatch(
            before ->
                hasFreeRelativeClaim(before, language) || hasGenericHeadClaim(before, language));
  }

  /**
   * Whether a negation governs {@code claim}, whose clause starts at {@code clauseStart}. In an
   * English review only what stands right before an "as" or "like" is read here, and {@link
   * EnglishStubs#settle} reads the rest of the sentence; in a pt-BR review a negation anywhere in
   * the clause before the lead governs it, even across an "e" or "mas" that coordinates a second
   * verb (keeping a claim is safer than posting a denial the author never wrote).
   */
  private static boolean claimNegated(
      String masked, Claim claim, int clauseStart, String language) {
    var leadAt = asIntroducing(masked, claim, clauseStart, language);
    if (leadAt < 0) {
      return negates(masked.substring(Math.max(0, clauseStart), claim.start()), language);
    }
    var clause =
        masked.substring(Math.max(0, negationScopeStart(masked, leadAt, language)), leadAt);
    if (ReviewLanguage.isPortuguese(language)) {
      return negates(clause, language);
    }
    return endsWithMatch(AS_LEAD_NEGATION, clause) || endsWithMatch(PREPOSITIONAL_NEGATION, clause);
  }

  /**
   * Where the clause a negation governs, ending at {@code end}, starts: a pt-BR lead word does not
   * open it, so "Não implementa o limite como a issue pede" keeps its negation.
   */
  private static int negationScopeStart(String sentence, int end, String language) {
    return ReviewLanguage.isPortuguese(language)
        ? breakBefore(sentence, end)
        : clauseStart(sentence, new Claim(end, end), language);
  }

  /**
   * Whether {@code prefix} ends with a generic head ("the features", "os recursos que") that the
   * claim after it restricts, rather than a source report.
   */
  private static boolean hasGenericHeadClaim(String prefix, String language) {
    return endsWithGenericHead(prefix, GENERIC_HEADS, language)
        || (ReviewLanguage.isPortuguese(language)
            && endsWithGenericHead(
                Normalizer.normalize(prefix, Normalizer.Form.NFC),
                PORTUGUESE_GENERIC_HEADS,
                language));
  }

  /** Whether {@code prefix} ends with one of {@code heads} that no source report governs. */
  private static boolean endsWithGenericHead(String prefix, GenericHeads heads, String language) {
    var start = heads.startAtEnd(prefix);
    return start >= 0 && !sourceReportingPrefix(prefix.substring(0, start), language);
  }

  /** Whether {@code clause} holds a negation or contrast marker in its language. */
  private static boolean negates(String clause, String language) {
    return NEGATION.matcher(clause).find()
        || PREPOSITIONAL_NEGATION.matcher(clause).find()
        || (ReviewLanguage.isPortuguese(language)
            && PORTUGUESE_NEGATION
                .matcher(Normalizer.normalize(clause, Normalizer.Form.NFC))
                .find());
  }

  /** Whether {@code prefix} makes a free-relative conformity claim before its source clause. */
  private static boolean hasFreeRelativeClaim(String prefix, String language) {
    return hasFreeRelativeClaim(prefix, FREE_RELATIVE, language)
        || (ReviewLanguage.isPortuguese(language)
            && hasFreeRelativeClaim(prefix, PORTUGUESE_FREE_RELATIVE, language));
  }

  /** Whether {@code prefix} ends with a free-relative object rather than a source report. */
  private static boolean hasFreeRelativeClaim(
      String prefix, Pattern freeRelative, String language) {
    var match = freeRelative.matcher(prefix);
    while (match.find()) {
      if (!sourceReportingPrefix(prefix.substring(0, match.start()), language)) {
        return true;
      }
    }
    return false;
  }

  /** Whether {@code text} contains a conformity claim not restricting a concrete noun. */
  private static boolean hasNonRestrictiveClaim(String text, String language) {
    for (var claim : claims(text, language)) {
      var before = text.substring(0, claim.start());
      if (!hasConcreteNounPhrase(before) || hasGenericHeadClaim(before, language)) {
        return true;
      }
    }
    return false;
  }

  /** Whether {@code text} ends with an article followed by a concrete noun phrase. */
  private static boolean hasConcreteNounPhrase(String text) {
    return ENDS_WITH_NOUN_PHRASE.matcher(text).find();
  }

  /**
   * {@code text} with code spans blanked out, even a span that closes on a later line, every index
   * kept: punctuation inside a code span is code, never the dash or comma that opens a claim's
   * clause.
   */
  private static String withoutCodeSpans(String text) {
    return maskCodeSpans(text, false);
  }

  /** The claim that closes {@code sentence}, or {@code null} when none does. */
  private static Claim closingClaim(String sentence, String language) {
    var found = claims(sentence, language);
    if (found.isEmpty()) {
      return null;
    }
    var last = found.getLast();
    return CLOSING.matcher(sentence.substring(last.end())).matches() ? last : null;
  }

  /** Every claim of {@code text}, in the order they stand. */
  private static List<Claim> claims(String text, String language) {
    var found = new ArrayList<Claim>();
    addClaims(text, ACTIVE_PATTERNS, found);
    addClaims(text, PASSIVE_PATTERNS, found);
    if (ReviewLanguage.isPortuguese(language)) {
      addClaims(text, PORTUGUESE_ACTIVE_PATTERNS, found);
      addClaims(text, PORTUGUESE_PASSIVE_PATTERNS, found);
      addClaims(text, PORTUGUESE_LEAD_VERB_PATTERNS, found);
    }
    found.sort(Comparator.comparingInt(Claim::start));
    return found;
  }

  /** Adds every match of {@code patterns} in {@code text} to {@code found}. */
  private static void addClaims(String text, List<Pattern> patterns, List<Claim> found) {
    for (var pattern : patterns) {
      var matcher = pattern.matcher(text);
      while (matcher.find()) {
        found.add(new Claim(matcher.start(), matcher.end()));
      }
    }
  }

  /** Compiles bounded source-verb patterns from their smaller alternatives. */
  private static List<Pattern> activePatterns(String sources, List<String> verbs, int flags) {
    var patterns = new ArrayList<Pattern>();
    for (var verb : verbs) {
      patterns.add(Pattern.compile("\\b" + sources + SPACE + verb + "\\b", flags));
    }
    return List.copyOf(patterns);
  }

  /** Compiles bounded lead-verb-source patterns, "como pede a issue", from the verb groups. */
  private static List<Pattern> leadVerbPatterns(String sources, List<String> verbs, int flags) {
    var patterns = new ArrayList<Pattern>();
    for (var verb : verbs) {
      patterns.add(
          Pattern.compile("\\b(?:como|conforme)" + SPACE + verb + SPACE + sources + "\\b", flags));
    }
    return List.copyOf(patterns);
  }

  /** Compiles bounded passive source patterns from their smaller participle alternatives. */
  private static List<Pattern> passivePatterns(
      String sources, List<String> participles, String marker, String prepositions, int flags) {
    var patterns = new ArrayList<Pattern>();
    for (var participle : participles) {
      patterns.add(
          Pattern.compile(
              "\\b" + marker + SPACE + participle + SPACE + prepositions + SPACE + sources + "\\b",
              flags));
    }
    return List.copyOf(patterns);
  }

  /** Compiles free-relative passive patterns from their smaller alternatives. */
  private static List<Pattern> freeRelativePassivePatterns(
      List<String> relativeForms,
      List<String> participles,
      String auxiliary,
      String prepositions,
      String sources,
      int flags) {
    var patterns = new ArrayList<Pattern>();
    for (var relativeForm : relativeForms) {
      for (var participle : participles) {
        patterns.add(
            Pattern.compile(
                "\\b"
                    + relativeForm
                    + SPACE
                    + "(?:"
                    + auxiliary
                    + SPACE
                    + ")?"
                    + participle
                    + SPACE
                    + prepositions
                    + SPACE
                    + sources
                    + "\\b",
                flags));
      }
    }
    return List.copyOf(patterns);
  }

  /** Whether {@code prefix} ends with an active source claim, with the selected language. */
  private static boolean sourceReportingPrefix(String prefix, String language) {
    var end = prefix.stripTrailing().length();
    return hasPatternEndingAt(prefix, end, ACTIVE_PATTERNS)
        || (ReviewLanguage.isPortuguese(language)
            && hasPatternEndingAt(prefix, end, PORTUGUESE_ACTIVE_PATTERNS));
  }

  private static boolean hasPatternEndingAt(String text, int end, List<Pattern> patterns) {
    for (var pattern : patterns) {
      var matcher = pattern.matcher(text);
      while (matcher.find()) {
        if (matcher.end() == end) {
          return true;
        }
      }
    }
    return false;
  }

  /** Whether the clause tail is a connector followed by a concrete noun phrase. */
  private static boolean hasRestrictiveNounPhrase(String text, String language) {
    var phraseText = codeSpansAsNounTokens(text);
    var connector = PHRASE_WORD.matcher(phraseText);
    while (connector.find()) {
      if (isRestrictiveConnector(connector.group().toLowerCase(Locale.ROOT), language)) {
        var phrase = withoutLeadingArticle(phraseText.substring(connector.end()).strip());
        if (PHRASE_WORDS.matcher(phrase).matches()) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Whether {@code word} connects a restrictive noun phrase; in a pt-BR review "as" is the article
   * ("e as rotas que a issue exige"), never the connector.
   */
  private static boolean isRestrictiveConnector(String word, String language) {
    return RESTRICTIVE_CONNECTORS.contains(word)
        && !(ReviewLanguage.isPortuguese(language) && "as".equals(word));
  }

  private static String codeSpansAsNounTokens(String text) {
    return maskCodeSpans(text, true);
  }

  private static String maskCodeSpans(String text, boolean preserveNonEmptyAsNoun) {
    var masked = text.toCharArray();
    var open = text.indexOf('`');
    while (open >= 0) {
      var close = text.indexOf('`', open + 1);
      if (close < 0) {
        maskUnclosedCodeSpan(masked, open, preserveNonEmptyAsNoun);
        break;
      }
      maskCodeSpan(text, masked, open, close, preserveNonEmptyAsNoun);
      open = text.indexOf('`', close + 1);
    }
    return new String(masked);
  }

  private static void maskCodeSpan(
      String text, char[] masked, int open, int close, boolean preserveNonEmptyAsNoun) {
    var hasText = preserveNonEmptyAsNoun && !text.substring(open + 1, close).isBlank();
    Arrays.fill(masked, open, close + 1, ' ');
    if (hasText) {
      masked[open + 1] = 'x';
    }
  }

  private static void maskUnclosedCodeSpan(
      char[] masked, int open, boolean preserveNonEmptyAsNoun) {
    if (preserveNonEmptyAsNoun) {
      masked[open] = ' ';
    }
  }

  private static String withoutLeadingArticle(String phrase) {
    var firstWord = PHRASE_WORD.matcher(phrase);
    if (firstWord.find() && ARTICLES.contains(firstWord.group().toLowerCase(Locale.ROOT))) {
      return phrase.substring(firstWord.end()).strip();
    }
    return phrase;
  }

  /**
   * Where the clause {@code claim} sits in starts, or {@code -1} when nothing opens one before it.
   * The region runs to the claim's end, so the "as" a passive claim starts with opens its own
   * clause. In a pt-BR review a lead word opens it only right before the claim ({@link
   * #PORTUGUESE_LEAD}).
   */
  private static int clauseStart(String sentence, Claim claim, String language) {
    var at = breakBefore(sentence, claim.end());
    if (ReviewLanguage.isPortuguese(language)) {
      return Math.max(at, portugueseLead(sentence, claim));
    }
    var leads = AS_LIKE_BREAK.matcher(sentence).region(0, claim.end());
    while (leads.find()) {
      at = Math.max(at, leads.start());
    }
    return at;
  }

  /** Where the last punctuation or "but" break before {@code end} starts; {@code -1} if none. */
  private static int breakBefore(String sentence, int end) {
    var at = -1;
    for (var pattern : CLAUSE_BREAKS) {
      at = Math.max(at, lastStart(pattern, sentence, end));
    }
    return at;
  }

  /** Where the last match of {@code pattern} before {@code end} starts; {@code -1} if none. */
  private static int lastStart(Pattern pattern, String text, int end) {
    var at = -1;
    var matches = pattern.matcher(text).region(0, end);
    while (matches.find()) {
      at = matches.start();
    }
    return at;
  }

  /**
   * Whether {@code facts} are no sentence though they {@link #stands stand}: a lone word
   * ("Implementa"); in a pt-BR review, "para" and one of {@link #PORTUGUESE_DANGLING_INFINITIVES}
   * ("… para explicar"); or, when {@code beforeComo} (the facts run straight into the cut "como"),
   * a preposition contraction and a comparison noun, the antecedent of that "como" ("… na forma",
   * "… da mesma forma").
   */
  private static boolean isFragment(String facts, String language, boolean beforeComo) {
    var nouns = Normalizer.normalize(codeSpansAsNounTokens(facts), Normalizer.Form.NFC);
    if (GenericHeads.TAIL_WORD.matcher(nouns).results().limit(2).count() < 2) {
      return true;
    }
    var words = GenericHeads.tailWords(nouns.stripTrailing());
    var n = words.size();
    if (!ReviewLanguage.isPortuguese(language) || n < 2) {
      return false;
    }
    var last = GenericHeads.word(nouns, words.get(n - 1));
    var before = GenericHeads.word(nouns, words.get(n - 2));
    if ("para".equals(before) && PORTUGUESE_DANGLING_INFINITIVES.contains(last)) {
      return true;
    }
    if (!beforeComo || !PORTUGUESE_COMPARISON_NOUNS.contains(last)) {
      return false;
    }
    if (PORTUGUESE_SAME.contains(before)) {
      return n > 2
          && PORTUGUESE_COMPARISON_CONTRACTIONS.contains(
              GenericHeads.word(nouns, words.get(n - 3)));
    }
    return PORTUGUESE_COMPARISON_CONTRACTIONS.contains(before);
  }

  /**
   * Whether the facts ending at {@code factsEnd} run straight into a "como" that opens the cut
   * clause at {@code clauseStart}, with no punctuation between: "na forma como a issue pede".
   */
  private static boolean runsIntoComo(String masked, int factsEnd, int clauseStart) {
    return factsEnd <= clauseStart
        && isUnicodeWhitespaceOnly(masked.substring(factsEnd, clauseStart))
        && PORTUGUESE_COMO_LEAD.matcher(masked).region(clauseStart, masked.length()).lookingAt();
  }

  /**
   * Where the lead word that opens {@code claim} starts, with the word paired with it: the claim's
   * own first word ("conforme pedido na issue") or the word right before it ("como a issue pede");
   * {@code -1} when neither leads into it.
   */
  private static int portugueseLead(String sentence, Claim claim) {
    var end = leadEnd(sentence, claim);
    var lead = PORTUGUESE_LEAD.matcher(sentence).region(0, end);
    if (!lead.find() || asksHow(sentence, lead.start(), end)) {
      return -1;
    }
    return lead.start();
  }

  /**
   * Where a lead word that runs straight into {@code claim} would end: after the claim's own first
   * word when that is one, at the claim's start otherwise.
   */
  private static int leadEnd(String sentence, Claim claim) {
    var own = LEAD_WORD.matcher(sentence).region(claim.start(), claim.end());
    return own.lookingAt() ? own.end() : claim.start();
  }

  /**
   * Whether the lead from {@code at} to {@code end} is a "como", paired or not ("exatamente como"),
   * that asks how after a verb of explaining.
   */
  private static boolean asksHow(String sentence, int at, int end) {
    if (!sentence.substring(at, end).strip().toLowerCase(Locale.ROOT).endsWith("como")) {
      return false;
    }
    var before = sentence.substring(0, at);
    var words = GenericHeads.tailWords(before);
    return !words.isEmpty()
        && PORTUGUESE_EXPLAINING_VERBS.contains(GenericHeads.word(before, words.getLast()));
  }

  /**
   * Where the lead word that introduces {@code claim} starts: in a pt-BR review, the lead that
   * opens its clause; otherwise the claim itself when it opens with "as", the clause break before
   * it when that break is "as" or "like"; {@code -1} otherwise.
   */
  private static int asIntroducing(String sentence, Claim claim, int clauseStart, String language) {
    if (ReviewLanguage.isPortuguese(language)) {
      return clauseStart >= 0 && clauseStart == portugueseLead(sentence, claim) ? clauseStart : -1;
    }
    if (startsWithAsLead(sentence, claim)) {
      return claim.start();
    }
    var opensWithAs =
        clauseStart >= 0
            && (sentence.regionMatches(true, clauseStart, "as", 0, 2)
                || sentence.regionMatches(true, clauseStart, "like", 0, 4));
    return opensWithAs ? clauseStart : -1;
  }

  private static boolean startsWithAsLead(String sentence, Claim claim) {
    return sentence.regionMatches(true, claim.start(), "as", 0, 2);
  }

  private static boolean endsWithMatch(Pattern pattern, String text) {
    var matcher = pattern.matcher(text);
    while (matcher.find()) {
      if (isUnicodeWhitespaceOnly(text.substring(matcher.end()))) {
        return true;
      }
    }
    return false;
  }

  static boolean isUnicodeWhitespaceOnly(String text) {
    return text.codePoints()
        .allMatch(
            character -> Character.isWhitespace(character) || Character.isSpaceChar(character));
  }

  /** Whether {@code facts} state something on their own, so the sentence can end with them. */
  private static boolean stands(String facts) {
    var masked = withoutCodeSpans(facts);
    var dangling = FINAL_WORD.matcher(masked);
    var hasDangling =
        dangling.find() && DANGLING_WORDS.contains(dangling.group(1).toLowerCase(Locale.ROOT));
    var negation = TRAILING_NEGATION.matcher(masked);
    var endsNegated = negation.find() && !codeSpanCompletesDanglingPhrase(facts, negation.start());
    return LETTER.matcher(masked).find()
        && !endsNegated
        && (!hasDangling
            || isUppercaseSingleLetterLabel(dangling.group(1))
            || codeSpanCompletesDanglingPhrase(facts, dangling.start()))
        && balanced(masked);
  }

  /** Whether the matched article is a capitalized one-letter label rather than a dangling word. */
  private static boolean isUppercaseSingleLetterLabel(String dangling) {
    var letters = dangling.codePoints().filter(Character::isLetter).toArray();
    return letters.length == 1 && Character.isUpperCase(letters[0]);
  }

  /** Whether a closed code span after the dangling word supplies its complement. */
  private static boolean codeSpanCompletesDanglingPhrase(String facts, int danglingStart) {
    var end = facts.length();
    var open = facts.lastIndexOf('`', end - 2);
    return end >= 2
        && facts.charAt(end - 1) == '`'
        && open >= danglingStart
        && !facts.substring(open + 1, end - 1).isBlank();
  }

  /** Whether every parenthesis in {@code text} opens before it closes and none is left open. */
  private static boolean balanced(String text) {
    var depth = 0;
    for (int i = 0; i < text.length(); i++) {
      var c = text.charAt(i);
      if (c == '(') {
        depth++;
      } else if (c == ')' && --depth < 0) {
        return false;
      }
    }
    return depth == 0;
  }

  /**
   * The mark {@code facts} end the sentence with, taken from what followed the claim; none when
   * they already end with one. {@code facts} are never empty here: {@link #stands} requires a
   * letter.
   */
  private static String terminal(String tail, String facts) {
    if (".!?".indexOf(facts.charAt(facts.length() - 1)) >= 0) {
      return "";
    }
    for (int i = tail.length() - 1; i >= 0; i--) {
      var mark = tail.charAt(i);
      if (".!?".indexOf(mark) >= 0) {
        return String.valueOf(mark);
      }
    }
    return "";
  }

  /**
   * {@code text} split into sentences ({@link OverviewScreen#sentences}) and numbered list markers,
   * each with its span in {@code text}. A list number the sentence splitter kept inside a sentence
   * ("2. implements…", "2) It…", "Changes:\n1.") is split out here outside code spans only on lines
   * where CommonMark opens or continues an ordered list, so a wrapped numeral inside a paragraph
   * ("Java\n25.") stays prose while a cut list item never leaves its number behind (#1886).
   */
  private static List<Part> parts(String text) {
    var sentences = OverviewScreen.sentences(text);
    var orderedLines = new BlockTracker().orderedListLines(text, CodeSpans.spans(text));
    var parts = new ArrayList<Part>(sentences.size());
    var cursor = 0;
    for (var sentence : sentences) {
      var start = text.indexOf(sentence, cursor);
      addParts(text, sentence, start, orderedLines, parts);
      cursor = start + sentence.length();
    }
    return parts;
  }

  /**
   * Tracks CommonMark paragraph and list boundaries line by line so a line-opening number is read
   * as a list marker only where CommonMark allows an ordered list to start or continue (#1886).
   */
  private static final class BlockTracker {
    private BlockState state = BlockState.NONE;
    private int quoteDepth;
    private int listIndent = -1;
    private char listDelimiter;

    List<LineSpan> orderedListLines(String text, List<CodeSpans.Span> codeSpans) {
      var accepted = new ArrayList<LineSpan>();
      var breaks = LINE_BREAK.matcher(text);
      var lineStart = 0;
      while (breaks.find()) {
        if (acceptsOrderedItem(text, lineStart, breaks.start(), codeSpans)) {
          accepted.add(new LineSpan(lineStart, breaks.start()));
        }
        lineStart = breaks.end();
      }
      if (acceptsOrderedItem(text, lineStart, text.length(), codeSpans)) {
        accepted.add(new LineSpan(lineStart, text.length()));
      }
      return accepted;
    }

    private boolean acceptsOrderedItem(
        String text, int lineStart, int lineEnd, List<CodeSpans.Span> codeSpans) {
      var trimmedEnd = trimTrailingHorizontalSpace(text, lineStart, lineEnd);
      var prefix = linePrefix(text, lineStart, trimmedEnd);
      updateQuoteDepth(prefix.quoteDepth());
      var pos = prefix.contentStart();
      if (pos == trimmedEnd) {
        reset();
        return false;
      }
      if (CodeSpans.inside(pos, codeSpans)) {
        return false;
      }
      var ordered = ORDERED_ITEM.matcher(text).region(pos, trimmedEnd);
      if (ordered.lookingAt()) {
        return acceptOrdered(text, prefix, ordered);
      }
      advanceNonOrdered(text, prefix, trimmedEnd);
      return false;
    }

    private void updateQuoteDepth(int newDepth) {
      if (newDepth > quoteDepth) {
        reset();
      } else if (newDepth < quoteDepth && state == BlockState.LIST) {
        state = BlockState.PARAGRAPH;
        listIndent = -1;
        listDelimiter = 0;
      }
      quoteDepth = newDepth;
    }

    private boolean acceptOrdered(String text, LinePrefix prefix, Matcher ordered) {
      var hasContent = ordered.start(2) >= 0;
      var delimiter = text.charAt(ordered.end(1));
      if (!canOpenOrderedItem(prefix.indent(), delimiter, ordered.group(1), hasContent)) {
        return false;
      }
      state = BlockState.LIST;
      var markerEnd = hasContent ? ordered.end(2) : ordered.end();
      listIndent = advanceColumn(prefix.indent(), text, prefix.contentStart(), markerEnd);
      listDelimiter = delimiter;
      return true;
    }

    private boolean canOpenOrderedItem(
        int indent, char delimiter, String number, boolean hasContent) {
      if (state == BlockState.NONE) {
        return true;
      }
      if (state == BlockState.LIST && indent < listIndent && delimiter == listDelimiter) {
        return true;
      }
      return "1".equals(number) && hasContent;
    }

    private void advanceNonOrdered(String text, LinePrefix prefix, int trimmedEnd) {
      var pos = prefix.contentStart();
      var bullet = BULLET_ITEM.matcher(text).region(pos, trimmedEnd);
      if (bullet.lookingAt()) {
        state = BlockState.LIST;
        listIndent = advanceColumn(prefix.indent(), text, pos, bullet.end());
        listDelimiter = 0;
      } else if (NON_PARAGRAPH_BLOCK.matcher(text).region(pos, trimmedEnd).lookingAt()) {
        reset();
      } else if (state == BlockState.NONE) {
        state = BlockState.PARAGRAPH;
      }
    }

    private void reset() {
      state = BlockState.NONE;
      listIndent = -1;
      listDelimiter = 0;
    }
  }

  /** Splits any accepted list number out of {@code sentence} into {@code out}. */
  private static void addParts(
      String text, String sentence, int offset, List<LineSpan> orderedLines, List<Part> out) {
    var matcher = LINE_LIST_NUMBER.matcher(sentence);
    var cursor = 0;
    while (matcher.find()) {
      var markerStart = matcher.start(1);
      var markerEnd = matcher.end(1);
      if (!inOrderedListLine(offset + markerStart, orderedLines)) {
        continue;
      }
      addBeforeMarker(text, offset + cursor, offset + matcher.start(), out);
      out.add(new Part(matcher.group(1), offset + markerStart, offset + markerEnd, true));
      cursor = skipHorizontalSpace(sentence, markerEnd, sentence.length());
    }
    if (cursor < sentence.length()) {
      out.add(
          new Part(sentence.substring(cursor), offset + cursor, offset + sentence.length(), false));
    }
  }

  /** Whether {@code pos} falls on one of the sorted, non-overlapping {@code orderedLines}. */
  private static boolean inOrderedListLine(int pos, List<LineSpan> orderedLines) {
    var low = 0;
    var high = orderedLines.size() - 1;
    while (low <= high) {
      var mid = (low + high) >>> 1;
      var line = orderedLines.get(mid);
      if (pos < line.start()) {
        high = mid - 1;
      } else if (pos >= line.end()) {
        low = mid + 1;
      } else {
        return true;
      }
    }
    return false;
  }

  /**
   * Adds the text in {@code [from, to)} before a line-opening marker, without trailing space or
   * trailing blank blockquote lines ({@code >}).
   */
  private static void addBeforeMarker(String text, int from, int to, List<Part> out) {
    var end = trimTrailingBlankLines(text, from, to);
    if (end > from) {
      out.add(new Part(text.substring(from, end), from, end, false));
    }
  }

  /** {@code to} moved back past trailing whitespace and trailing blank blockquote lines. */
  private static int trimTrailingBlankLines(String text, int from, int to) {
    var end = to;
    while (true) {
      while (end > from && isUnicodeSpace(text.charAt(end - 1))) {
        end--;
      }
      if (end <= from) {
        return from;
      }
      var lineStart = lastLineStart(text, from, end);
      if (!startsLine(text, lineStart) || !isBlankBlockquote(text, lineStart, end)) {
        return end;
      }
      end = lineStart;
    }
  }

  private static int lastLineStart(String text, int from, int end) {
    var at = end;
    while (at > from && !isLineBreak(text.charAt(at - 1))) {
      at--;
    }
    return at;
  }

  private static boolean startsLine(String text, int pos) {
    return pos == 0 || isLineBreak(text.charAt(pos - 1));
  }

  private static boolean isBlankBlockquote(String text, int from, int end) {
    for (int i = from; i < end; i++) {
      var c = text.charAt(i);
      if (c != '>' && !isHorizontalSpace(c)) {
        return false;
      }
    }
    return true;
  }

  private static LinePrefix linePrefix(String text, int lineStart, int lineEnd) {
    var pos = lineStart;
    var quoteDepth = 0;
    while (pos < lineEnd) {
      var afterSpaces = skipHorizontalSpace(text, pos, lineEnd);
      if (text.charAt(afterSpaces) != '>') {
        return new LinePrefix(quoteDepth, advanceColumn(0, text, pos, afterSpaces), afterSpaces);
      }
      quoteDepth++;
      pos = afterSpaces + 1;
      if (pos < lineEnd && isHorizontalSpace(text.charAt(pos))) {
        pos++;
      }
    }
    return new LinePrefix(quoteDepth, 0, lineEnd);
  }

  private static int advanceColumn(int column, String text, int from, int to) {
    var col = column;
    for (int i = from; i < to; i++) {
      col = text.charAt(i) == '\t' ? col + 4 - (col % 4) : col + 1;
    }
    return col;
  }

  private static int trimTrailingHorizontalSpace(String text, int start, int end) {
    var at = end;
    while (at > start && isHorizontalSpace(text.charAt(at - 1))) {
      at--;
    }
    return at;
  }

  private static int skipHorizontalSpace(String text, int from, int end) {
    var at = from;
    while (at < end && isHorizontalSpace(text.charAt(at))) {
      at++;
    }
    return at;
  }

  private static boolean isUnicodeSpace(char c) {
    return Character.isWhitespace(c) || Character.isSpaceChar(c) || isLineBreak(c);
  }

  private static boolean isLineBreak(char c) {
    return LINE_BREAK_CHARS.indexOf(c) >= 0;
  }

  private static boolean isHorizontalSpace(char c) {
    return c == '\t' || Character.getType(c) == Character.SPACE_SEPARATOR;
  }

  /** Whether at least one non-marker sentence part survived screening. */
  private static boolean hasKeptSentence(List<Part> parts, List<String> results) {
    for (int i = 0; i < parts.size(); i++) {
      if (!parts.get(i).listNumber() && results.get(i) != null) {
        return true;
      }
    }
    return false;
  }

  /**
   * Drops every list number whose item lost all its sentences (#1886). A number whose item still
   * has text, or that had no item sentences after it, stays.
   */
  private static void dropBareListNumbers(String text, List<Part> parts, List<String> results) {
    for (int i = 0; i < parts.size(); i++) {
      if (parts.get(i).listNumber() && itemLostAllText(text, parts, results, i)) {
        results.set(i, null);
      }
    }
  }

  /** Whether the list item opened at {@code marker} had at least one sentence and none survived. */
  private static boolean itemLostAllText(
      String text, List<Part> parts, List<String> results, int marker) {
    var hasItem = false;
    for (int j = marker + 1; j < parts.size() && continuesItem(text, parts, j); j++) {
      if (results.get(j) != null) {
        return false;
      }
      hasItem = true;
    }
    return hasItem;
  }

  /**
   * Whether part {@code index} belongs to the list item opened before it: another list number opens
   * a new item; text on the same line stays in the item, and so does a single indented continuation
   * line that does not open a Markdown block ({@link PurposeLead#startsBlock}).
   */
  private static boolean continuesItem(String text, List<Part> parts, int index) {
    var part = parts.get(index);
    if (part.listNumber()) {
      return false;
    }
    var gap = text.substring(parts.get(index - 1).end(), part.start());
    return lineBreaks(gap) == 0
        || (INDENTED_BREAK.matcher(gap).matches() && !PurposeLead.startsBlock(part.text()));
  }

  /** Rejoins the surviving entries of {@code results} with the breaks that belong between them. */
  private static String joinKept(String text, List<Part> parts, List<String> results) {
    var kept = new StringBuilder();
    var previous = -1;
    for (int at = 0; at < parts.size(); at++) {
      var screened = results.get(at);
      if (screened == null) {
        continue;
      }
      if (previous >= 0) {
        kept.append(breakBetween(text, parts, previous, at));
      }
      kept.append(screened);
      previous = at;
    }
    return kept.toString();
  }

  /**
   * The break kept between kept part {@code from} and kept part {@code to}: a list number whose
   * item still has text keeps its own gap so it stays inline with what is left of its item, never
   * bare above an indented continuation. Otherwise, the widest break between them.
   */
  private static String breakBetween(String text, List<Part> parts, int from, int to) {
    if (parts.get(from).listNumber() && continuesItem(text, parts, from + 1)) {
      return text.substring(parts.get(from).end(), parts.get(from + 1).start());
    }
    return widestBreak(text, parts, from, to);
  }

  /**
   * The break with the most line breaks among those between part {@code from} and part {@code to};
   * of equals, the last, so a paragraph break around a cut sentence stays.
   */
  private static String widestBreak(String text, List<Part> parts, int from, int to) {
    String widest = null;
    for (int j = from; j < to; j++) {
      var gap = text.substring(parts.get(j).end(), parts.get(j + 1).start());
      if (widest == null || lineBreaks(gap) >= lineBreaks(widest)) {
        widest = gap;
      }
    }
    return widest;
  }

  /** The line breaks of {@code text}. */
  private static long lineBreaks(String text) {
    return LINE_BREAK.matcher(text).results().count();
  }

  /**
   * Each cut, by what it took and the sentence's place; the sentence is model text, never logged.
   */
  private static void log(String what, int at, int of) {
    Log.infof("Conformity screen %s %d of %d: PurposeConformity", what, at + 1, of);
  }

  private static boolean isBlank(String text) {
    return text == null || text.isBlank();
  }
}
