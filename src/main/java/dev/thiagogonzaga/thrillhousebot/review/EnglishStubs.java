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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Settles what is posted of a sentence whose English claim {@link PurposeConformity} cut (#1862).
 * One that is nothing but a stub without its claim goes ("It explains", "It implements the fee the
 * same way"). One whose facts are denied, or end like a stub but may say more, stays as written: a
 * claim that stays does less harm than a denial nobody wrote or a lost fact.
 */
final class EnglishStubs {

  private static final String SPACE = PurposeConformity.SPACE;
  private static final String WORD_START = "(?<![\\p{L}\\p{N}_'’-])";
  private static final String WORD = "[\\p{L}\\p{N}'’-]++";
  private static final String ADVERBS = "(?:(?:now|also|then|still|will|simply)" + SPACE + ")*+";

  /** A claim led by "as" or "like", with the punctuation before it. */
  private static final Pattern AS_CLAIM =
      Pattern.compile("\\P{L}*+(?:as|like)" + SPACE, Pattern.CASE_INSENSITIVE);

  /** A lead with a degree word, which may belong to the facts: "works exactly as". */
  private static final Pattern DEGREE_LEAD =
      Pattern.compile(
          "\\b(?:just|exactly|precisely)" + SPACE + "(?:as|like)" + SPACE,
          Pattern.CASE_INSENSITIVE);

  /**
   * The change and a bare verb or two, or a verb, at most an article and one word, and "the same
   * way" running into the claim. After a noun the verb ends in "-s", so "The change log" is none;
   * "IT" is no pronoun.
   */
  private static final Pattern STUB =
      Pattern.compile(
          WORD_START
              + "(?:(?:[Ii]t|[Tt]hey|[Ww]e)"
              + SPACE
              + ADVERBS
              + "\\p{L}++|(?:[Tt]his (?:PR|pull request)|[Tt]he change)".replace(" ", SPACE)
              + SPACE
              + ADVERBS
              + "(?:(?<=will[\\s\\p{Zs}])\\p{L}++|\\p{L}++(?<=s)))"
              + "(?: and \\p{L}++|(?: (?:the|an?) ".replace(" ", SPACE)
              + WORD
              + ")?(?: in)? the same (?:way|manner)\\z(?= ))?\\z".replace(" ", SPACE));

  /**
   * Facts the claim may complete: "the way", "in an identical manner"; before "as" or "like" also
   * "as strict", "as many retries", "such limits", "the same payload".
   */
  private static final Pattern COMPARISON =
      Pattern.compile(
          WORD_START
              + "(?:(?:way|manner|fashion)\\z(?="
              + SPACE
              + ")|(?:similarly|(?:as|such|same)(?:"
              + SPACE
              + WORD
              + "){0,3}+)\\z(?="
              + SPACE
              + "(?:as|like)"
              + SPACE
              + "))",
          Pattern.CASE_INSENSITIVE);

  /** Plain words and one closing mark: no markup, quote or bracket a dropped sentence breaks. */
  private static final Pattern PLAIN =
      Pattern.compile("\\p{L}[\\p{L}\\p{N}\\s\\p{Zs},#'’—–-]*+[.!?]?");

  /** A list number, which would be left alone without the sentence after it. */
  private static final Pattern NUMBERED = Pattern.compile("\\d\\.\\W*+\\z");

  private EnglishStubs() {}

  /**
   * What to post of {@code sentence}, of which the screen left {@code cut}: that, the sentence
   * unchanged, or {@code null} when it goes. {@code before} is the text up to it.
   */
  static String settle(String before, String sentence, String cut, String language) {
    if (cut == null || cut.equals(sentence)) {
      return cut;
    }
    // The cut is the facts and, when the claim took it along, the closing mark.
    var end = sentence.startsWith(cut) ? cut.length() : cut.length() - 1;
    var facts = ContrastMarkers.EMPHASIS.matcher(sentence.substring(0, end)).replaceAll("");
    var claim = sentence.substring(end);
    if (DEGREE_LEAD.matcher(facts + claim).find() || denied(facts, claim, language)) {
      return sentence;
    }
    var stub = ending(STUB, facts, claim);
    if (stub.find()) {
      var whole =
          stub.start() == 0
              && AS_CLAIM.matcher(claim).lookingAt()
              && PLAIN.matcher(sentence).matches();
      return whole && !NUMBERED.matcher(before).find() ? null : sentence;
    }
    return ending(COMPARISON, facts, claim).find() ? sentence : cut;
  }

  /**
   * Whether {@code facts} hold a denier ("not", "no", "rarely") before a claim led by "as" or
   * "like". In a pt-BR review the screen itself reads negations, and "no" is a contraction.
   */
  private static boolean denied(String facts, String claim, String language) {
    return !ReviewLanguage.isPortuguese(language)
        && AS_CLAIM.matcher(claim).lookingAt()
        && ContrastMarkers.ENGLISH.denies(facts, facts.length());
  }

  /** Where {@code pattern} ends {@code facts}: {@code \z} is their end, a lookahead the claim. */
  private static Matcher ending(Pattern pattern, String facts, String claim) {
    return pattern.matcher(facts + claim).region(0, facts.length()).useTransparentBounds(true);
  }
}
