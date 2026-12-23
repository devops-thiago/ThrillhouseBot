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
import java.util.regex.Pattern;

/**
 * The English facts that a cut claim would leave as a stub (#1862): a verb with no object ("It
 * explains") or a comparison the cut "as" completed ("It implements the fee the same way", "It is
 * as strict"). {@link PurposeConformity} drops such a sentence only when it says nothing else
 * ({@link #isWhole}), and leaves it as it was written in every other case: these patterns are no
 * parser, and a claim that stays does less harm than a lost fact or a denial nobody wrote.
 */
final class EnglishStubs {

  private static final String SPACE = PurposeConformity.SPACE;
  private static final String WORD = "[\\p{L}\\p{N}_'’-]++";
  private static final String WORD_START = "(?<![\\p{L}\\p{N}_'’-])";
  private static final String WORD_END = "(?![\\p{L}\\p{N}_'’-])";
  private static final int FLAGS = Pattern.CASE_INSENSITIVE;

  private static final String PRONOUN = anyOf("it", "they", "we", "it'll", "they'll", "we'll");

  private static final String MODAL =
      anyOf("will", "can", "could", "would", "should", "must", "may", "might");

  /** An adverb or auxiliary before the verb; "They apply limits" has a verb in "-ly". */
  private static final String MODIFIERS =
      "(?:(?:"
          + anyOf(
              "now", "also", "then", "just", "only", "still", "even", "always", "already", "both",
              "yet")
          + "|"
          + MODAL
          + "|(?!"
          + anyOf("apply", "reapply", "supply", "rely", "reply", "comply", "imply", "multiply")
          + ")\\p{L}*ly)"
          + SPACE
          + ")*+";

  /** A verb, with "has" before a participle: "has explained", but not "has pagination". */
  private static final String VERB =
      MODIFIERS
          + "(?!"
          + anyOf("it", "they", "we", "this", "the", "a", "an")
          + ")(?:"
          + anyOf("has", "have", "had")
          + SPACE
          + MODIFIERS
          + "\\p{L}*[^\\P{L}e]ed"
          + WORD_END
          + "|"
          + WORD
          + ")";

  /** One verb, or a list of them: "parses, validates, and stores". */
  private static final String VERBS =
      VERB
          + "(?:(?:,"
          + SPACE
          + "(?:(?:and|or)"
          + SPACE
          + ")?+|"
          + SPACE
          + "(?:and|or)"
          + SPACE
          + ")"
          + VERB
          + ")*+";

  /**
   * Verbs that end the facts, after a pronoun, a negated auxiliary, or a line that opens on a
   * subject naming the change. Any other subject ("The endpoint paginates") leaves complete facts.
   */
  private static final Pattern BARE_VERB =
      Pattern.compile(
          WORD_START
              + "(?:"
              + PRONOUN
              + "|\\p{L}*n't|"
              + anyOf("never", "neither", "nor", "cannot", "no longer")
              + "|"
              + "(?:"
              + MODAL
              + "|"
              + anyOf("do", "does", "did", "has", "have", "had")
              + ")"
              + SPACE
              + "not|^[^\\p{L}\\p{N}\\n]*+(?:"
              + anyOf("this", "the changes", "these changes")
              + "|"
              + anyOf("this", "the")
              + SPACE
              + anyOf(
                  "pr",
                  "pull request",
                  "change set",
                  "change",
                  "commit",
                  "patch",
                  "update",
                  "implementation")
              + "))"
              + SPACE
              + VERBS
              + "\\z",
          FLAGS | Pattern.MULTILINE);

  /** "the same way": a comparison also when the source follows it with no "as". */
  private static final Pattern WAY =
      Pattern.compile(
          WORD_START
              + anyOf(
                  "the",
                  "a",
                  "this",
                  "that",
                  "same",
                  "similar",
                  "exact",
                  "identical",
                  "equivalent",
                  "expected")
              + SPACE
              + anyOf("way", "ways", "manner", "fashion")
              + "\\z",
          FLAGS);

  /** "as strict", "as many retries", "such limits", "the same payload": no clause between. */
  private static final Pattern COMPARISON =
      Pattern.compile(
          WORD_START
              + "(?:similarly|same|"
              + anyOf("as", "such", "same")
              + "(?:"
              + SPACE
              + "(?!"
              + anyOf("and", "or", "but", "when", "while", "if", "in", "on", "for", "with", "to")
              + ")"
              + WORD
              + "){1,3}+)\\z",
          FLAGS);

  /**
   * A single line that is a stub from its first word to its last, with one short object at most.
   */
  private static final Pattern WHOLE =
      Pattern.compile(
          "(?!.*+\\R)[^\\p{L}\\p{N}]*+(?:"
              + PRONOUN
              + "|this"
              + SPACE
              + anyOf("pr", "pull request", "change")
              + ")"
              + SPACE
              + VERBS
              + "(?:(?:"
              + SPACE
              + anyOf("the", "a", "an")
              + "(?:"
              + SPACE
              + WORD
              + "){1,2}|"
              + SPACE
              + WORD
              + ")?(?:"
              + SPACE
              + "in)?"
              + SPACE
              + anyOf("the", "a", "the exact")
              + SPACE
              + anyOf("same", "similar")
              + SPACE
              + anyOf("way", "manner", "fashion")
              + ")?",
          FLAGS);

  private EnglishStubs() {}

  /**
   * Whether {@code facts}, with code spans read as nouns, end like a stub. {@code beforeLead}: they
   * run straight into the cut "as" or "like"; {@code beforeSource}: into the source itself.
   */
  static boolean endStub(String facts, boolean beforeLead, boolean beforeSource) {
    var text = plain(facts);
    return BARE_VERB.matcher(text).find()
        || ((beforeLead || beforeSource) && WAY.matcher(text).find())
        || (beforeLead && COMPARISON.matcher(text).find());
  }

  /** Whether {@code facts} that {@link #endStub end like a stub} say nothing else. */
  static boolean isWhole(String facts) {
    return WHOLE.matcher(plain(facts)).matches();
  }

  /** {@code facts} without emphasis markup, accents composed and apostrophes straight. */
  private static String plain(String facts) {
    return ContrastMarkers.EMPHASIS
        .matcher(Normalizer.normalize(facts, Normalizer.Form.NFC).replace('’', '\''))
        .replaceAll("");
  }

  /** A pattern for one of {@code words}, whole. */
  private static String anyOf(String... words) {
    return "(?:" + String.join("|", words).replace(" ", SPACE) + ")" + WORD_END;
  }
}
