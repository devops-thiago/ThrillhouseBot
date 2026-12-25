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

import java.util.List;
import java.util.Map;

/**
 * The words with which a purpose hedges a claim of the PR description or a linked issue, in one
 * language ({@link HedgedSentence}, #1703). Each list holds what the sentences the summary call
 * posted need, and no more: a wording it does not hold keeps its sentence. They are written in
 * lower case and without accents, as the sentence is read.
 */
record HedgeLexicon(Map<Part, Phrases> phrases) {

  /** The part a phrase plays in a sentence. */
  enum Part {
    /** Opens a clause anywhere: "but". */
    CONTRAST,
    /** Opens one after a comma and before a {@link #SHORT} subject: "and". */
    JOINER,
    /** Opens one after a comma: "which". */
    RELATIVE,
    /** An introductory phrase with its comma: "in addition,". */
    INTRO,
    /** A source credited before what the change does: "as issue #12 asks,". */
    LEAD,
    /** Opens a clause saying what a source says: "the description also claims". */
    REPORT,
    /** A verb of change that opens a clause: "adds". */
    CHANGE,
    /** The change or its code as a subject: "this change". */
    CHANGE_SUBJECT,
    /** Opens a source's claim as a subject of any length: "the description's claim that". */
    CLAIM,
    /** Opens a short subject: "the". */
    SHORT,
    /** An article, which inside a short subject belongs to another noun. */
    INNER,
    /** Opens a clause inside another: "when". No short subject holds one. */
    SUBORDINATE,
    /** Ties a short subject to a source: "described". */
    DESCRIBED,
    /** Points back at a claim just reported: "those claims". */
    BACK,
    /** The predicate "is unconfirmed", which needs no word on what was read. */
    UNCONFIRMED,
    /** The predicate "is not shown", which does. */
    UNSHOWN,
    /** What was read, as the summary call names it: "by the files listed". */
    BY_FILES,
    /** The same as any clause may name it, the code or the diff included: "in the diff". */
    READ,
    /** "No changed file declares". */
    DENIAL,
    /** A word with which a denial points back at the claim: "such". */
    POINTER,
    /** The predicate "is only the author's stated intent". */
    INTENT,
    /** "Treat it as the author's stated intent". */
    INSTRUCTION,
    /** What may follow a hedge after "which" or a parenthesis: "only declares", "see". */
    REASON
  }

  private static final String FILES = "the changed files ?declared ?names";
  private static final String LISTED = "the files listed";
  private static final String INTENDED = "the author's stated intent";

  static final HedgeLexicon ENGLISH =
      new HedgeLexicon(
          Map.ofEntries(
              Map.entry(Part.CONTRAST, Phrases.of("but|though|although")),
              Map.entry(Part.JOINER, Phrases.of("and|so")),
              Map.entry(Part.RELATIVE, Phrases.of("which")),
              Map.entry(
                  Part.INTRO,
                  Phrases.of(
                      "note that",
                      "however ,",
                      "in addition ,",
                      "based|judging on|by the changed files ,",
                      "based on the files listed ,",
                      "from the changed files alone ,")),
              Map.entry(
                  Part.LEAD,
                  Phrases.of(
                      "as ?the issue|description ?# asks|says ,",
                      "as described in issue # ,",
                      "per|according ?to ?the issue|description ?# ,")),
              Map.entry(
                  Part.REPORT,
                  Phrases.of(
                      "the ?linked description|issue|author ?# ?also|additionally"
                          + " says|states|claims|asks",
                      "per the description , the|it")),
              Map.entry(
                  Part.CHANGE,
                  Phrases.of(
                      "adds|introduces|implements|removes|replaces|updates|fixes|refactors|moves")),
              Map.entry(
                  Part.CHANGE_SUBJECT,
                  Phrases.of(
                      "the|this change|code|diff", "the pull request", "the changed code|files")),
              Map.entry(
                  Part.CLAIM,
                  Phrases.of(
                      "the description's|author's|issue's claimed",
                      "the description's|author's|issue's claim|claims that|of|about")),
              Map.entry(Part.SHORT, Phrases.of("the|this|that|those|several|it|no|treat")),
              Map.entry(Part.INNER, Phrases.of("the|a")),
              Map.entry(Part.SUBORDINATE, Phrases.of("that|who|whose|when|where|if|while")),
              Map.entry(Part.DESCRIBED, Phrases.of("described|claimed")),
              Map.entry(Part.BACK, Phrases.of("this|that ?claim", "those claims", "much of that")),
              Map.entry(
                  Part.UNCONFIRMED,
                  Phrases.of(
                      "is|are|remain|remains unconfirmed",
                      "cannot be confirmed",
                      "are not evidenced in the diff")),
              Map.entry(Part.UNSHOWN, Phrases.of("is|are not shown|confirmed|borne ?out")),
              Map.entry(Part.BY_FILES, Phrases.of("by " + FILES, "by " + LISTED)),
              Map.entry(
                  Part.READ,
                  Phrases.of(
                      "by|in|from " + FILES,
                      "by " + LISTED,
                      "by the ?declared code|diff|implementation")),
              Map.entry(
                  Part.DENIAL,
                  Phrases.of(
                      "no changed file declares|evidences",
                      FILES + " do not show",
                      "the changed code declares no")),
              Map.entry(Part.POINTER, Phrases.of("it|them|one|such")),
              Map.entry(Part.INTENT, Phrases.of("is only " + INTENDED, "is " + INTENDED + " only")),
              Map.entry(Part.INSTRUCTION, Phrases.of("treat it as " + INTENDED + " ?only")),
              Map.entry(Part.REASON, Phrases.of("only declares", "see"))));

  /** The Portuguese equivalents, read in a pt-BR review when the English words cut nothing. */
  static final HedgeLexicon PORTUGUESE =
      new HedgeLexicon(
          Map.ofEntries(
              Map.entry(Part.CONTRAST, Phrases.of("mas")),
              Map.entry(Part.JOINER, Phrases.of("e")),
              Map.entry(Part.RELATIVE, Phrases.of("que")),
              Map.entry(
                  Part.INTRO,
                  Phrases.of("no entanto ,", "alem disso ,", "com base nos arquivos alterados ,")),
              Map.entry(Part.LEAD, Phrases.of("como a issue pede ,")),
              Map.entry(Part.REPORT, Phrases.of("a descricao|issue ?tambem diz|promete|pede")),
              Map.entry(Part.CHANGE, Phrases.of("adiciona|implementa|remove|corrige")),
              Map.entry(Part.CHANGE_SUBJECT, Phrases.of("a mudanca", "o codigo alterado")),
              Map.entry(Part.CLAIM, Phrases.of("a alegacao da descricao de")),
              Map.entry(Part.SHORT, Phrases.of("a|o|nenhum")),
              Map.entry(Part.INNER, Phrases.of("a")),
              Map.entry(Part.SUBORDINATE, Phrases.of("que|quando|se")),
              Map.entry(Part.DESCRIBED, Phrases.of("descrita|descrito")),
              Map.entry(Part.BACK, Phrases.of("isso")),
              Map.entry(
                  Part.UNCONFIRMED,
                  Phrases.of("nao e|esta confirmada|confirmado", "nao pode ser confirmado")),
              Map.entry(Part.UNSHOWN, Phrases.of("nao e mostrada")),
              Map.entry(Part.BY_FILES, Phrases.of("pelos arquivos listados")),
              Map.entry(Part.READ, Phrases.of("pelos arquivos alterados|listados")),
              Map.entry(Part.DENIAL, Phrases.of("nenhum arquivo alterado declara")),
              Map.entry(Part.POINTER, Phrases.of("que o")),
              Map.entry(Part.INTENT, Phrases.of("e apenas a intencao declarada do autor")),
              Map.entry(
                  Part.INSTRUCTION,
                  Phrases.of("trate-a apenas como a intencao declarada do autor")),
              Map.entry(Part.REASON, Phrases.of("ver"))));

  /** Where the longest phrase of {@code part} starting at word {@code at} ends; -1 for none. */
  int end(Part part, List<String> words, int at) {
    return phrases.get(part).end(words, at);
  }
}
