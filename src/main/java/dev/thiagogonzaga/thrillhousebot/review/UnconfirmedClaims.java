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
 * claim of the PR description is "unconfirmed by the files listed", or is "the author's stated
 * intent only". A claim the change does not back belongs to Description vs. Implementation.
 *
 * <p>The rule is narrow on purpose: a wrong cut loses a true statement, while a hedge that stays
 * only reads badly, and the prompt forbids it too. A sentence goes when it is a claim and a hedge
 * naming the evidence, in the prompt's words, and nothing else ({@link #WHOLE}); a closing clause
 * goes only from text known to stand without it ({@link #STANDS_ALONE}), which stays word for word;
 * neither goes when a sentence next to it speaks of it. Code spans, quotes and a purpose laid out
 * in lists, headings or tables are not read. English only.
 */
final class UnconfirmedClaims {

  private static final String BE = "(?:is|are|was|were|remains?)";

  /** What was looked at, as the summary prompt names it. */
  private static final String EVIDENCE =
      "(?:by|from|in) (?:the )?+(?:changed files['’] declared names|declared names|declared code"
          + "|files listed|listed files|list of changed files|changed files)";

  private static final String INTENT = "the author['’]s stated intent";

  private static final String HEDGE =
      ("(?:(?:" + BE + " (?:not (?:shown|confirmed)|unconfirmed|unverified)")
          + ("|cannot be (?:confirmed|verified)) " + EVIDENCE)
          + ("|" + BE + " (?:only " + INTENT + "|" + INTENT + " only))");

  /** Words that join a second statement: what holds one is more than a claim and its hedge. */
  private static final String JOINING =
      "and|or|but|nor|yet|so|as|that|which|who|whose|where|when|while|whereas|if|unless|until"
          + "|because|since|though|although|however|what|whatever|whichever|how|why|whether"
          + "|something|anything|nothing|once|[\\p{L}-]*ing";

  /** With what opens an object or a predicate too: the noun a described part goes by has none. */
  private static final String STATING =
      JOINING
          + "|the|a|an|every|this|these|those|its|their|it|they|is|are|was|were|has|have|had|does"
          + "|do|can|says|states|warns|reports|shows|notes|flags|checks|lists|marks";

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
              + ("(?:, which only declares " + words(JOINING + "|new|with", 20) + ")?")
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

  /** The only text a closing clause is cut from, when none of {@link #SPOILING} is in it. */
  private static final Pattern STANDS_ALONE =
      compiled(
          "(?:(?:(?:this|the) (?:change|pull request) )?+(?:adds|introduces|creates)"
              + "|the description says [^;]++; the changed code shows) [^;]++");

  /**
   * Words that govern the hedge too ("Adds a hold when …"), credit the change with a source or make
   * it one about reviews, a comma that opens no list, and ends that announce something.
   */
  private static final Pattern SPOILING =
      compiled(
          "\\b(?:when|whenever|if|where|while|whose|unless|until|because|since|whether|although"
              + "|though|given|once|provided|in case|as long as|that|which|who|what|whatever|asks?"
              + "|all|every|everything|both|each|nothing|none|only|match(?:es)?|covers?|backs?|backed"
              + "|supports?(?![^;]{0,200}; the changed code shows )|accurate|consistent|complete|full"
              + "|criteria|criterion|claim(?:s|ed)?|described|promised|issues?|descriptions?(?! says )"
              + "|\\p{L}*bots?|gaps?|findings?|verdicts?|prompts?|summary|summaries|prs|pull requests"
              + "|review(?:s|ers?)?|approv\\p{L}*|comments?|overviews?|threads?|evals?)\\b"
              + "|:(?!//)|,(?![^,]*\\band\\b)[^,]*+\\z"
              + "|(?:[—–…-]|\\b(?:is|rather|follow(?:s|ing)|exceptions?|caveats?))\\z");

  /** What opens a sentence that speaks of the one before it, past a "Treat it as …". */
  private static final Pattern POINTS_BACK =
      compiled(
          "\\s*+(?:treat it as "
              + INTENT
              + "(?: only)?+[.!?]*+ )?+(?:the same|neither|nor|so|both"
              + "|instead|in fact|as a result|therefore|that|those|these|they|its"
              + "|it (?:is|was|has|remains)|this(?! (?:change|pull request|pr)\\b))\\b");

  /** What announces the hedges after it. */
  private static final Pattern ANNOUNCING = compiled("\\b(?:claims are|caveats?|one exception)\\b");

  /** Text between double quotes: someone else's words. */
  private static final Pattern QUOTED = Pattern.compile("\"[^\"]++\"|“[^“”]*+”");

  /** A line that opens a list item, a heading, a quote, a table or a fence. */
  private static final Pattern BLOCK =
      Pattern.compile("(?m)^[ \\t]*+(?:(?:[-*+>]|#{1,6}|\\d{1,9}[.)])[ \\t]|\\||```)");

  private UnconfirmedClaims() {}

  /**
   * {@code summary} with those cut from its purpose, itself when there was none. Each cut is
   * recorded on {@code cuts}, and logged by its place, never its text, when they log (#1626).
   */
  static ReviewResponse.Summary screen(ReviewResponse.Summary summary, PurposeCuts cuts) {
    var text = summary == null || summary.prPurpose() == null ? "" : summary.prPurpose().strip();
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
    var pointsBack = POINTS_BACK.matcher(masked);
    var kept = new StringBuilder();
    var previous = -1;
    var announced = false;
    var cut = false;
    for (var at = 0; at < spans.size(); at++) {
      var sentence = sentences.get(at);
      var end = spans.get(at)[1];
      var read = masked.substring(spans.get(at)[0], end);
      announced |= ANNOUNCING.matcher(read).find();
      var needed = announced || pointsBack.region(end, masked.length()).lookingAt();
      var left = needed ? sentence : withoutHedge(sentence, read, cut);
      cut = !left.equals(sentence);
      if (cut && (left.isEmpty() ? cuts.cut(at) : cuts.clauseCut())) {
        Log.infof(
            "Claim screen cut purpose %s %d of %d: UnconfirmedClaims",
            left.isEmpty() ? "sentence" : "the closing clause of sentence", at + 1, spans.size());
      }
      if (!left.isEmpty()) {
        if (previous >= 0) {
          kept.append(PurposeConformity.widestBreak(text, spans, previous, at));
        }
        kept.append(left);
        previous = at;
      }
    }
    return kept.toString();
  }

  /**
   * {@code sentence} without its hedge, read in {@code masked}: "" when nothing else is in it,
   * itself when it holds none or may need it. A "Treat it as …" that is a sentence of its own goes
   * only when {@code cutBefore}, with the claim it speaks of.
   */
  private static String withoutHedge(String sentence, String masked, boolean cutBefore) {
    var treat = TREAT.matcher(masked);
    var end = treat.find() ? treat.start() : masked.length();
    if (end == 0) {
      return cutBefore ? "" : sentence;
    }
    var head = masked.substring(0, end);
    if (WHOLE.matcher(head).matches()) {
      return "";
    }
    var clause = CLAUSE.matcher(head);
    if (clause.find()) {
      end = clause.start();
    }
    var left = sentence.substring(0, end);
    return end < masked.length()
            && STANDS_ALONE.matcher(masked.substring(0, end)).matches()
            && !SPOILING.matcher(masked.substring(0, end)).find()
            && PurposeConformity.stands(left)
        ? left + PurposeConformity.terminal(sentence.substring(end), left)
        : sentence;
  }

  /** {@code text} with every code span and quote as one long word, each index kept. */
  private static String masked(String text) {
    var masked = text.toCharArray();
    CodeSpans.spans(text).forEach(span -> Arrays.fill(masked, span.start(), span.end(), 'x'));
    var quotes = QUOTED.matcher(new String(masked)).results();
    quotes.forEach(quote -> Arrays.fill(masked, quote.start(), quote.end(), 'x'));
    return new String(masked);
  }

  /** Up to {@code most} words, none in {@code excluded}, with no mark between them. */
  private static String words(String excluded, int most) {
    return ("(?:(?!(?:" + excluded + ")\\b)[-#./'’]*+[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}#./'’-]*+")
        + ("(?:(?<!\\.) ?+|\\z)){1," + most + "}?");
  }

  /** {@code regex} in any case, a space in it standing for any run of white space. */
  private static Pattern compiled(String regex) {
    return Pattern.compile(
        regex.replace(" ?+", "\\s*+").replace(" ", "\\s++"),
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
  }
}
