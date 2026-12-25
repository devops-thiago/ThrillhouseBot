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

import dev.thiagogonzaga.thrillhousebot.review.ai.CodeSpans;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import java.util.Arrays;
import java.util.regex.Pattern;

/**
 * Cuts from "What this PR does" what the summary call says about its own checking (#1703): that a
 * claim of the PR description is "not shown by the changed files' declared names" or "unconfirmed
 * by the files listed", or is to be read as "the author's stated intent only". A claim the change
 * does not back belongs to the Description vs. Implementation section and the findings.
 *
 * <p>The rule is narrow on purpose, since a cut that is wrong loses a true statement while a hedge
 * that stays only reads badly, and the prompt forbids the wording too. A hedge counts only when it
 * names the evidence that was looked at, in the prompt's own words. A sentence goes whole when it
 * is a claim and its hedge and nothing else ({@link #WHOLE}). Otherwise only a clause that closes
 * the sentence goes ({@link #CLAUSE}, {@link #TREAT}), when the text before it can end there
 * ({@link #NEEDS_THE_REST}), and that text stays word for word. Code spans and double quotes are
 * masked first, and a purpose laid out in lists, headings or tables is not read. English only.
 */
final class UnconfirmedClaims {

  private static final String BE = "(?:is|are|was|were|remains?)";

  /** What was looked at, as the summary prompt names it. */
  private static final String EVIDENCE =
      "(?:by|from|in) (?:the )?+(?:changed files['’] declared names|declared names|declared code"
          + "|files listed|listed files|list of changed files|changed files)";

  private static final String INTENT = "the author['’]s stated intent";

  private static final String HEDGE =
      "(?:"
          + (BE + " (?:not (?:shown|confirmed)|unconfirmed|unverified) " + EVIDENCE)
          + ("|cannot be (?:confirmed|verified) " + EVIDENCE)
          + ("|" + BE + " only " + INTENT)
          + ("|" + BE + " " + INTENT + " only)");

  /** Words that join a second statement: what holds one is more than a claim and its hedge. */
  private static final String JOINING =
      "and|or|but|nor|yet|so|as|that|which|who|whose|where|when|while|whereas|if|unless|until"
          + "|because|since|though|although|however";

  /** With what opens an object or a predicate too: the noun a described part goes by has none. */
  private static final String STATING =
      JOINING
          + "|the|a|an|this|these|those|its|their|it|they|is|are|was|were|has|have|had|does|do|can"
          + "|says|states|warns|reports|shows|notes|flags|checks|lists|marks";

  private static final String SOURCE =
      "(?:(?:pr |pull request )?+description|(?:pr )?+author|(?:linked )?+issue)['’]s";

  private static final String CLAIM =
      ("(?:the " + SOURCE + " claims? (?:that|of|about) " + words(JOINING, 40))
          + ("|the (?:" + SOURCE + " claimed|described|claimed) " + words(STATING, 10) + ")");

  private static final String END = "[.!?]*+\\z";

  /** A sentence that is a claim and its hedge and nothing else. */
  private static final Pattern WHOLE =
      compiled(
          "(?:(?:note that|however,|(?:based on|judging by|from) the changed files(?: alone)?+,) )?+"
              + (CLAIM + HEDGE)
              + ("(?:, which only declares " + words(JOINING, 20) + ")?")
              + END);

  /** The clause that closes a sentence with a hedge, on a claim or on "the flag". */
  private static final Pattern CLAUSE =
      compiled(
          "(?:;|[,;] (?:even though|but|though|although|however,?+)) (?:"
              + (CLAIM + HEDGE)
              + ("|the " + words(STATING, 10) + BE + " unconfirmed " + EVIDENCE + ")")
              + END);

  /** The instruction to the reader that closes a sentence, or is one. */
  private static final Pattern TREAT =
      compiled("(?:\\A|(?:;|, so) )treat it as " + INTENT + "(?: only)?+" + END);

  /**
   * What keeps a sentence as it is when it stands before the hedge: a word that may govern the
   * hedge too ("Holds a seat when it is paid, but …"), one that makes the change itself about
   * claims and their review, an end no sentence has beyond those {@link PurposeConformity#stands}
   * knows, or a bare claim or a phrase that only leads into a statement ("As the issue asks").
   */
  private static final Pattern NEEDS_THE_REST =
      compiled(
          "\\b(?:when|whenever|if|where|while|whose|unless|until|because|since|whether|although"
              + "|though|given|not only|bots?|gaps?|findings?|verdicts?|prompts?|reviewers?"
              + "|summary|summaries|prs|pull requests)\\b"
              + "|(?:[,;:(—–-]|\\b(?:so|yet|even|still|all|however|addition|specifically))\\z"
              + ("|\\A" + CLAIM + "\\z")
              + "|(?:\\A|;)\\s*+(?:as|per|in|on|for|from|by|with|at|after|before|besides|beyond"
              + "|despite|based|according|judging|also|finally)\\b[^,;]*+\\z");

  /** Text between double quotes on one line: someone else's words. */
  private static final Pattern QUOTED = Pattern.compile("\"[^\"\\n]++\"|“[^“”\\n]*+”");

  /** A line that opens a list item, a heading, a quote, a table or a fence. */
  private static final Pattern BLOCK =
      Pattern.compile(
          "^[ \\t]*+(?:(?:[-*+>]|#{1,6}|\\d{1,9}[.)])[ \\t]|\\||```)", Pattern.MULTILINE);

  private UnconfirmedClaims() {}

  /**
   * {@code summary} with those sentences and clauses cut from its purpose; the same instance when
   * there was none, and {@code null} for {@code null}. Each cut is recorded on {@code cuts}, and
   * logged by its place when {@code cuts} logs (#1626).
   */
  static ReviewResponse.Summary screen(ReviewResponse.Summary summary, PurposeCuts cuts) {
    if (summary == null || summary.prPurpose() == null) {
      return summary;
    }
    var text = summary.prPurpose().strip();
    if (text.isEmpty() || BLOCK.matcher(text).find()) {
      return summary;
    }
    var left = withoutHedges(text, cuts);
    if (left.isEmpty()) {
      cuts.empty();
    }
    return left.equals(text) ? summary : PurposeLead.withPurpose(summary, left);
  }

  private static String withoutHedges(String text, PurposeCuts cuts) {
    var masked = masked(text);
    var sentences = OverviewScreen.sentences(text);
    var spans = PurposeConformity.spansOf(text, sentences);
    var kept = new StringBuilder();
    var previous = -1;
    for (var at = 0; at < spans.size(); at++) {
      var sentence = sentences.get(at);
      var span = spans.get(at);
      var left = withoutHedge(sentence, masked.substring(span[0], span[1]), at - previous > 1);
      if (left.isEmpty()) {
        if (cuts.cut(at)) {
          log("sentence", at, spans.size());
        }
        continue;
      }
      if (!left.equals(sentence) && cuts.clauseCut()) {
        log("the closing clause of sentence", at, spans.size());
      }
      if (previous >= 0) {
        kept.append(PurposeConformity.widestBreak(text, spans, previous, at));
      }
      kept.append(left);
      previous = at;
    }
    return kept.toString();
  }

  /**
   * {@code sentence} without its hedge, read in {@code masked}: "" when nothing else is in it,
   * itself when it holds none or cannot end before it. A "Treat it as …" that is a sentence of its
   * own goes only {@code afterCut}, with the claim it speaks of.
   */
  private static String withoutHedge(String sentence, String masked, boolean afterCut) {
    var treat = TREAT.matcher(masked);
    var end = treat.find() ? treat.start() : masked.length();
    if (end == 0) {
      return afterCut ? "" : sentence;
    }
    var head = masked.substring(0, end);
    if (WHOLE.matcher(head).matches()) {
      return "";
    }
    var clause = CLAUSE.matcher(head);
    if (clause.find()) {
      end = clause.start();
    }
    var left = sentence.substring(0, end).stripTrailing();
    return end < masked.length()
            && PurposeConformity.stands(left)
            && !NEEDS_THE_REST.matcher(masked.substring(0, left.length())).find()
        ? left + PurposeConformity.terminal(sentence.substring(end), left)
        : sentence;
  }

  /** {@code text} with every code span and quote as one long word, each index kept. */
  private static String masked(String text) {
    var masked = text.toCharArray();
    CodeSpans.spans(text).forEach(span -> Arrays.fill(masked, span.start(), span.end(), 'x'));
    QUOTED
        .matcher(new String(masked))
        .results()
        .forEach(quote -> Arrays.fill(masked, quote.start(), quote.end(), 'x'));
    return new String(masked);
  }

  /**
   * Up to {@code most} words, none in {@code excluded}, with no mark, nor a period, between them.
   */
  private static String words(String excluded, int most) {
    return "(?:(?!(?:"
        + excluded
        + ")\\b)[-#./'’]*+[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}#./'’-]*+(?:(?<!\\.) ?+|\\z)){1,"
        + most
        + "}?";
  }

  /** {@code regex} in any case, a space in it standing for any run of white space. */
  private static Pattern compiled(String regex) {
    return Pattern.compile(
        regex.replace(" ?+", "\\s*+").replace(" ", "\\s++"),
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
  }

  /** Each cut, by its place; the sentence is model text, never logged. */
  private static void log(String what, int at, int of) {
    Log.infof("Claim screen cut purpose %s %d of %d: UnconfirmedClaims", what, at + 1, of);
  }
}
