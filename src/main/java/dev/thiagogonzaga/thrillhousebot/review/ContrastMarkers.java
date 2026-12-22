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
import java.util.regex.Pattern;

/**
 * The closed list of markers with which a purpose says itself that the change differs from its
 * source ("differs from what the PR description states", "o oposto do que a issue pede") (#1843).
 * One governs a claim only when nothing before it in the clause denies it and the claim is its
 * direct object: a free relative, "how", a generic head or the source itself. Otherwise the marker
 * counts for nothing, and the rules of {@link PurposeConformity} decide as if it were not listed.
 *
 * @param marker the markers; the group {@code verb} holds one that takes its object with no
 *     preposition ("contradicts")
 * @param denier what may deny a marker, wherever it stands before it; "from" only right before one
 *     ending in "-ing" ("from deviating from"), since elsewhere it is an ordinary preposition
 * @param relative a free relative or "how", as the whole object
 * @param heads the generic heads ("the features")
 */
record ContrastMarkers(Pattern marker, Pattern denier, Pattern relative, GenericHeads heads) {

  private static final String SPACE = "[\\s\\p{Zs}]++";
  private static final String OPTIONAL_SPACE = "[\\s\\p{Zs}]*+";

  /** Not inside a word, nor after the single hyphen of a compound ("built-in contrast to"). */
  private static final String WORD_START = "(?<![\\p{L}\\p{N}_\\u2010\\u2011]|(?<!-)-)";

  private static final String WORD_END = "(?![\\p{L}\\p{N}_'’\\u2010\\u2011-])";

  private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;

  /** Emphasis markup, which is no part of the words; an underscore inside a name is no markup. */
  private static final Pattern EMPHASIS =
      Pattern.compile("\\*++|(?<![\\p{L}\\p{N}_])_++|_++(?![\\p{L}\\p{N}])");

  /**
   * The object of a marker that ends in a preposition may also be the source itself ("differently
   * than the PR description states") or the claim's own lead word ("differently than as described
   * in"). After a bare verb a lead word starts another claim ("rules that contradict as the issue
   * asks").
   */
  private static final Pattern SOURCE_OR_LEAD =
      Pattern.compile("(?:(?:as|like|como|conforme)" + SPACE + ")?+", FLAGS);

  /** The third-person, infinitive and gerund forms of "contradizer", which is irregular. */
  private static final String CONTRADIZER =
      "contradi(?:z(?:em|er|erem|endo|iam?)?|sse(?:ram|r|rem|ssem?)?|gam?|r(?:á|ão|iam?))";

  private static final ContrastMarkers ENGLISH =
      new ContrastMarkers(
          words(
              "(?<verb>contradict(?:s|ed|ing)?)",
              "differ(?:s|ed|ing)? from",
              "different(?:ly)? (?:from|than)",
              "deviat(?:es?|ed|ing) from",
              "diverg(?:es?|ed|ing) from",
              "the inverse of",
              "the (?:(?:exact|direct|complete) )?opposite of",
              "opposite to",
              "in contrast to"),
          Pattern.compile(
              words(
                          "not|cannot|never|nor|neither|no|none|nothing|nobody|without|against",
                          "hardly|barely|scarcely|rarely|seldom",
                          "avoid(?:s|ed|ing)?",
                          "prevent(?:s|ed|ing)?",
                          "stop(?:s|ped|ping)?",
                          "ceas(?:es?|ed|ing)",
                          "keep(?:s|ing)?|kept")
                      .pattern()
                  + "|n['’]t\\b|"
                  + words("from").pattern()
                  + "(?=[\\p{L}]++(?<=ing)"
                  + WORD_END
                  + ")\\z",
              FLAGS),
          words("(?:what|whatever|whichever|everything)(?: that)?|how"),
          PurposeConformity.GENERIC_HEADS);

  /**
   * The Portuguese markers, read in NFC-normalised text. A contraction is split, so that its
   * article opens the object: "do que" as "d" and "o que", "daquilo que" as "d" and "aquilo que".
   */
  private static final ContrastMarkers PORTUGUESE =
      new ContrastMarkers(
          Pattern.compile(
              WORD_START
                  + "(?:"
                  + words(
                          "(?<verb>" + CONTRADIZER + "|" + arVerb("contrari") + ")",
                          "em contraste com",
                          "opost[oa]s? a")
                      .pattern()
                  + "|"
                  + anyOf(
                      irVerb("difer", "difir"),
                      "diferentes?|diferentemente",
                      irVerb("diverg", "divirj"),
                      "o inverso|o (?:exato )?oposto")
                  + SPACE
                  + "(?:de"
                  + WORD_END
                  + "|d(?=(?:[oa]s?|aquilo)"
                  + WORD_END
                  + "))|opost[oa]s?"
                  + SPACE
                  + "a(?=os?"
                  + WORD_END
                  + "))"
                  + OPTIONAL_SPACE,
              FLAGS),
          words(
              "não|nunca|jamais|nem|sem|nada|nenhuma?|ninguém",
              "pouco|mal|dificilmente|raramente",
              arVerb("evit"),
              irVerb("imped", "impeç"),
              arVerb("deix"),
              arVerb("cess"),
              arVerb("par") + " de"),
          words("(?:tudo )?(?:o|aquilo) que|tudo que|qualquer coisa que"),
          PurposeConformity.PORTUGUESE_GENERIC_HEADS);

  /**
   * Whether the last marker of {@code clause} governs the claim that starts where the clause ends,
   * code spans read as nouns. {@code relativeClaim} tells a claim that opens with its own free
   * relative ("what was asked in issue #N"), which must stand right after the marker.
   */
  static boolean govern(String clause, boolean relativeClaim, String language) {
    var text = EMPHASIS.matcher(Normalizer.normalize(clause, Normalizer.Form.NFC)).replaceAll("");
    return ENGLISH.governs(text, relativeClaim)
        || (ReviewLanguage.isPortuguese(language) && PORTUGUESE.governs(text, relativeClaim));
  }

  private boolean governs(String text, boolean relativeClaim) {
    var start = -1;
    var end = 0;
    var bareVerb = false;
    var markers = marker.matcher(text);
    while (markers.find()) {
      start = markers.start();
      end = markers.end();
      bareVerb = markers.group("verb") != null;
    }
    if (start < 0 || denies(text, start)) {
      return false;
    }
    var object = text.substring(end);
    if (relativeClaim) {
      return object.isEmpty();
    }
    return relative.matcher(object).matches()
        || heads.startAtEnd(object) == 0
        || (!bareVerb && SOURCE_OR_LEAD.matcher(object).matches());
  }

  /**
   * Whether a denier stands before the marker at {@code start}. The search ends there: that is
   * where {@code \z} matches, while a lookahead still reads the marker itself (transparent bounds).
   * So "from" counts only when an "-ing" marker follows it, not in "from billing and differs from".
   */
  private boolean denies(String text, int start) {
    return denier.matcher(text).region(0, start).useTransparentBounds(true).find();
  }

  /** The third-person, infinitive and gerund forms of a regular Portuguese verb in "-ar". */
  private static String arVerb(String stem) {
    return stem + "(?:am?|ar(?:em|am|á|ão|iam?)?|ando|avam?|ou|em?|assem?)";
  }

  /**
   * The same forms of a Portuguese verb in "-ir", whose present subjunctive has a stem of its own
   * ("diferir", "difira").
   */
  private static String irVerb(String stem, String subjunctiveStem) {
    return "(?:"
        + stem
        + "(?:em?|ir(?:em|am|á|ão|iam?)?|indo|iam?|iu|issem?)|"
        + subjunctiveStem
        + "am?)";
  }

  /** Any of {@code phrases} as whole words, with the white space after them. */
  private static Pattern words(String... phrases) {
    return Pattern.compile(WORD_START + anyOf(phrases) + WORD_END + OPTIONAL_SPACE, FLAGS);
  }

  /** A group matching any of {@code phrases}, whatever white space stands between their words. */
  private static String anyOf(String... phrases) {
    return "(?:" + String.join("|", List.of(phrases)).replace(" ", SPACE) + ")";
  }
}
