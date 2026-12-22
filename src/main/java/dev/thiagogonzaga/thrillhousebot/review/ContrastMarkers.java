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
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The closed list of markers with which a purpose says itself that the change differs from its
 * source ("differs from what the PR description states", "o oposto do que a issue pede"), and how
 * one governs a claim (#1843). It does only when the claim completes its object: nothing but a free
 * relative, a determiner or quantifier and up to {@link #MAX_NOUN_WORDS} other words stand between
 * them. So "a cache different from the old one as the issue asks" and "which differs from the old
 * one and does what the issue asks" contrast something else, and the claim after them stands.
 *
 * @param marker the markers, as whole words
 * @param denial a negation right before a marker, which turns it into a conformity claim ("does not
 *     differ from", "without contradicting")
 * @param doubters the words that deny a marker from further off, up to a coordinator ("none of
 *     which contradicts"): it then keeps nothing, and the claim is read as if it were not there
 * @param openers what may open the object: free relatives, determiners and quantifiers
 * @param linkers the "of" that joins the object's words
 * @param breakers the words that end the object, so that what follows is not the marker's
 */
record ContrastMarkers(
    Pattern marker,
    Pattern denial,
    Set<String> doubters,
    Set<String> openers,
    Set<String> linkers,
    Set<String> breakers) {

  /** What a contrast marker makes of the claim after it. */
  enum Reading {
    /** No listed marker governs the claim, or one does that the clause casts doubt on. */
    NONE,
    /** The sentence says the change differs from the source. */
    CONTRAST,
    /** The marker is negated, so the sentence claims conformity. */
    DENIED
  }

  /** How many words that are no determiner, quantifier or "of" the marker's object may hold. */
  private static final int MAX_NOUN_WORDS = 2;

  private static final String SPACE = "[\\s\\p{Zs}]++";

  /**
   * Where a listed phrase may start: not inside a word, nor after the single hyphen of a compound
   * ("built-in contrast to"); a dash, "--" included, is no hyphen.
   */
  private static final String WORD_START = "(?<![\\p{L}\\p{N}_\\u2010\\u2011]|(?<!-)-)";

  private static final String WORD_END = "(?![\\p{L}\\p{N}_'’\\u2010\\u2011-])";

  /** Emphasis markup, which is no part of the words; an underscore inside a name is no markup. */
  private static final Pattern EMPHASIS =
      Pattern.compile("\\*++|(?<![\\p{L}\\p{N}_])_++|_++(?![\\p{L}\\p{N}])");

  /** The words that lead into a claim; right after a marker, one stands for the whole object. */
  private static final Set<String> LEADS = Set.of("as", "like", "como", "conforme");

  /** The relative pronouns that may close the object: "the features that", "a regra que". */
  private static final Set<String> RELATIVES = Set.of("that", "which", "que");

  /** The words after which one of {@link #doubters} no longer reaches a marker. */
  private static final Set<String> COORDINATORS = Set.of("and", "or", "but", "e", "ou", "mas");

  private static final ContrastMarkers ENGLISH =
      new ContrastMarkers(
          Pattern.compile(
              WORD_START
                  + anyOf(
                      Stream.of(
                          "differ from",
                          "differs from",
                          "differing from",
                          "different from",
                          "differently from",
                          "differently than",
                          "contradict",
                          "contradicts",
                          "contradicted",
                          "contradicting",
                          "deviate from",
                          "deviates from",
                          "deviated from",
                          "deviating from",
                          "the inverse of",
                          "the opposite of",
                          "opposite to",
                          "in contrast to"))
                  + WORD_END,
              Pattern.CASE_INSENSITIVE),
          denial(
              "|n['’]t",
              Stream.of(
                  "not",
                  "cannot",
                  "never",
                  "nor",
                  "no longer",
                  "without",
                  "instead of",
                  "rather than",
                  "avoid",
                  "avoids",
                  "avoiding",
                  "stop",
                  "stops"),
              Stream.of("at all", "any", "be", "being")),
          Set.of(
              "no",
              "none",
              "nothing",
              "neither",
              "hardly",
              "barely",
              "scarcely",
              "rarely",
              "seldom"),
          Set.of(
              "what",
              "whatever",
              "whichever",
              "everything",
              "how",
              "all",
              "any",
              "both",
              "each",
              "some",
              "most",
              "part",
              "the",
              "a",
              "an",
              "its",
              "this",
              "that",
              "these",
              "those"),
          Set.of("of"),
          Set.of(
              "and", "or", "but", "nor", "not", "no", "none", "nothing", "to", "by", "for", "with",
              "without", "in", "on", "at", "from", "than", "as", "like"));

  /** The Portuguese markers, read in NFC-normalised text. */
  private static final ContrastMarkers PORTUGUESE =
      new ContrastMarkers(
          Pattern.compile(
              WORD_START
                  + anyOf(
                      Stream.of(
                              withPrepositions(
                                  Stream.of(
                                      "difere",
                                      "diferem",
                                      "diferir",
                                      "diferindo",
                                      "diferente",
                                      "diferentes",
                                      "diferentemente",
                                      "diverge",
                                      "divergem",
                                      "divergir",
                                      "divergindo",
                                      "o inverso",
                                      "o oposto"),
                                  "de",
                                  "do",
                                  "da",
                                  "dos",
                                  "das"),
                              withPrepositions(
                                  Stream.of("oposto", "oposta", "opostos", "opostas"),
                                  "a",
                                  "ao",
                                  "à",
                                  "aos",
                                  "às"),
                              Stream.of(
                                  "contradiz",
                                  "contradizem",
                                  "contradizer",
                                  "contradizendo",
                                  "em contraste com"))
                          .flatMap(phrases -> phrases))
                  + WORD_END,
              Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE),
          denial(
              "",
              Stream.of(
                  "não",
                  "nunca",
                  "jamais",
                  "nem",
                  "sem",
                  "em vez de",
                  "evita",
                  "evitam",
                  "evitar",
                  "evitando"),
              Stream.of("é", "são", "ser", "está", "estão", "foi", "foram")),
          Set.of(
              "nada", "nenhum", "nenhuma", "ninguém", "pouco", "mal", "dificilmente", "raramente"),
          Set.of(
              "o",
              "a",
              "os",
              "as",
              "um",
              "uma",
              "que",
              "tudo",
              "todo",
              "toda",
              "todos",
              "todas",
              "qualquer",
              "aquilo",
              "cada",
              "ambos",
              "ambas",
              "parte"),
          Set.of("de", "do", "da", "dos", "das"),
          Set.of(
              "e",
              "ou",
              "mas",
              "nem",
              "não",
              "nada",
              "nenhum",
              "nenhuma",
              "para",
              "por",
              "pelo",
              "pela",
              "com",
              "sem",
              "em",
              "no",
              "na",
              "nos",
              "nas",
              "ao",
              "aos",
              "à",
              "às",
              "como",
              "conforme"));

  /**
   * What the last listed marker of {@code clause} makes of the claim that follows the clause's last
   * word: the clause runs up to the claim, code spans read as nouns, and includes the claim's own
   * lead word or free relative.
   */
  static Reading read(String clause, String language) {
    var text = EMPHASIS.matcher(Normalizer.normalize(clause, Normalizer.Form.NFC)).replaceAll("");
    var english = ENGLISH.reading(text);
    return english == Reading.NONE && ReviewLanguage.isPortuguese(language)
        ? PORTUGUESE.reading(text)
        : english;
  }

  private Reading reading(String text) {
    var markers = marker.matcher(text);
    var start = -1;
    var end = -1;
    while (markers.find()) {
      start = markers.start();
      end = markers.end();
    }
    if (start < 0 || !objectOnly(text.substring(end))) {
      return Reading.NONE;
    }
    var before = text.substring(0, start);
    if (denial.matcher(before).find()) {
      return Reading.DENIED;
    }
    return doubted(before) ? Reading.NONE : Reading.CONTRAST;
  }

  /** Whether {@code between} is the marker's object as far as the claim that completes it. */
  private boolean objectOnly(String between) {
    if (!PurposeConformity.isUnicodeWhitespaceOnly(
        GenericHeads.TAIL_WORD.matcher(between).replaceAll(""))) {
      return false;
    }
    var words = words(between);
    if (words.size() == 1 && LEADS.contains(words.getFirst())) {
      return true;
    }
    var nouns = 0;
    for (int at = 0; at < words.size(); at++) {
      var word = words.get(at);
      if (breakers.contains(word)) {
        return false;
      }
      if (openers.contains(word) || RELATIVES.contains(word)) {
        if (nouns > 0 && !(at == words.size() - 1 && RELATIVES.contains(word))) {
          return false;
        }
      } else if (!linkers.contains(word)) {
        nouns++;
      }
    }
    return nouns <= MAX_NOUN_WORDS;
  }

  /** Whether one of {@link #doubters} stands {@code before} a marker, with no coordinator after. */
  private boolean doubted(String before) {
    var words = words(before);
    for (int at = words.size() - 1; at >= 0 && !COORDINATORS.contains(words.get(at)); at--) {
      if (doubters.contains(words.get(at))) {
        return true;
      }
    }
    return false;
  }

  /** The words of {@code text}, in lower case. */
  private static List<String> words(String text) {
    return GenericHeads.TAIL_WORD
        .matcher(text)
        .results()
        .map(word -> word.group().toLowerCase(Locale.ROOT))
        .toList();
  }

  /**
   * One of {@code negations}, or a negation ending in {@code suffix}, then at most one of {@code
   * fillers}, at the end of the text.
   */
  private static Pattern denial(String suffix, Stream<String> negations, Stream<String> fillers) {
    return Pattern.compile(
        "(?:"
            + WORD_START
            + anyOf(negations)
            + suffix
            + ")"
            + SPACE
            + "(?:"
            + anyOf(fillers)
            + SPACE
            + ")?+\\z",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
  }

  /** Each of {@code stems} before each of {@code prepositions}: "difere de", "difere do". */
  private static Stream<String> withPrepositions(Stream<String> stems, String... prepositions) {
    return stems.flatMap(
        stem -> Stream.of(prepositions).map(preposition -> stem + " " + preposition));
  }

  /** A group matching any of {@code phrases}, whatever white space stands between their words. */
  private static String anyOf(Stream<String> phrases) {
    return phrases.collect(Collectors.joining("|", "(?:", ")")).replace(" ", SPACE);
  }
}
