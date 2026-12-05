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

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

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
 *       ("It implements what the PR description states") is the claim instead and is cut.
 *   <li><b>A negated claim stays.</b> "It does not implement the features the PR description
 *       states" is true, and a negation anywhere before the claim leaves the sentence alone.
 *   <li><b>Punctuation inside a code span is code.</b> A comma or dash in a span such as {@code
 *       `A,B`} never opens the claim's clause.
 * </ul>
 *
 * <p>A claim that closes its sentence is cut at clause level when the facts before the dash, comma,
 * semicolon, colon, parenthesis or "as" that opens its clause stand on their own: they are kept and
 * the sentence ends as it did. Facts holding an unclosed parenthesis do not stand on their own, so
 * the sentence goes; when it was the first one with a sentence after it the paragraph is opened by
 * a lead computed from the changed files ({@link PurposeLead}). Nothing else in the summary is
 * touched: findings, gaps and file summaries are carried through as they were.
 */
final class PurposeConformity {

  /** The pull request's own text a claim may credit, with an optional possessive. */
  private static final String PR_SOURCE =
      "(?:pr|pull\\s++request)(?:['’]s)?\\s++(?:description|body|title)";

  /** A linked issue, with its number or key when the claim writes one. */
  private static final String ISSUE_SOURCE = "(?:linked\\s++)?issue(?:\\s++[\\w./-]*+#?\\d{1,7})?";

  /** The acceptance criteria a linked issue lists. */
  private static final String CRITERIA_SOURCE = "acceptance\\s++criteri(?:a|on)";

  /** A source named on its own: "the description", "the title", "the body". */
  private static final String PLAIN_SOURCE = "(?:description|body|title)";

  /** One source, with the article a claim may write before it. */
  private static final String SOURCE =
      "(?:(?:the|its)\\s++)?(?:"
          + PR_SOURCE
          + "|"
          + ISSUE_SOURCE
          + "|"
          + CRITERIA_SOURCE
          + "|"
          + PLAIN_SOURCE
          + ")";

  /** Two or more sources joined by "and": "the title and linked issue ThrillhouseBot-test#283". */
  private static final String SOURCES = SOURCE + "(?:\\s++and\\s++" + SOURCE + ")*+";

  /** The verbs that say a source states what the change does. */
  private static final String VERB =
      "(?:state[sd]?|says?|said|describes?|asks?(?:\\s++for)?|asked(?:\\s++for)?"
          + "|requires?|required|specif(?:ies|y|ied)|requests?|requested|promises?|promised"
          + "|lists?|listed|outlines?|outlined|calls?\\s++for|called\\s++for|expects?|expected"
          + "|wants?|wanted|demands?|demanded)";

  /** A source and a verb of stating: "the features the PR description states". */
  private static final Pattern ACTIVE =
      Pattern.compile("(?i)\\b" + SOURCES + "\\s++" + VERB + "\\b");

  /** The participles of {@link #VERB} a passive claim uses: "as described in the PR body". */
  private static final String PARTICIPLE =
      "(?:said|described|stated|specified|required|requested|asked(?:\\s++for)?|expected|wanted|demanded|outlined|listed|promised|called\\s++for)";

  /** A passive claim: what the change does, as a source has it written. */
  private static final Pattern PASSIVE =
      Pattern.compile("(?i)\\bas\\s++" + PARTICIPLE + "\\s++(?:in|by)\\s++" + SOURCES + "\\b");

  /**
   * What may open the clause a claim sits in: a dash, a comma, a semicolon, a colon, a parenthesis
   * or the "as" that leads into it.
   */
  private static final Pattern CLAUSE_BREAK =
      Pattern.compile("[—–]\\s*+|(?<=\\s)-\\s++|,\\s*+|;\\s*+|:\\s*+|\\(\\s*+|(?<=\\s)as\\s++");

  /** What may follow a claim that closes its sentence: closing punctuation and markup only. */
  private static final Pattern CLOSING = Pattern.compile("[\\s\"'”’)\\]*_`.!?]*+");

  /**
   * A free-relative object the claim completes: "what the description states" is a claim about the
   * whole of what the source says, so the sentence goes when its facts cannot be cut away from it.
   */
  private static final Pattern FREE_RELATIVE =
      Pattern.compile("(?i)\\b(?:what|whatever|whichever|everything|who|whoever)\\s*+\\z");

  /** Punctuation the facts before a claim may end with, which the cut leaves out. */
  private static final Pattern TRAILING_BREAK = Pattern.compile("[,;:—–\\s-]++\\z");

  /** A letter, without which the text before a claim states nothing. */
  private static final Pattern LETTER = Pattern.compile("\\p{L}");

  /**
   * A word the facts before a claim cannot end on: a coordinator, a preposition or an article
   * leaves the clause it opened hanging.
   */
  private static final Pattern DANGLING =
      Pattern.compile(
          "(?i)\\b(?:and|or|but|nor|plus|including|with|as|than|to|of|for|in|on|at|by|from|the|a"
              + "|an)\\W*+\\z");

  /** A negation, which governs the claim after it and makes the sentence true. */
  private static final Pattern NEGATION =
      Pattern.compile(
          "(?i)\\b(?:not|cannot|never|without|nor|neither|no\\s++longer|unlike|instead\\s++of"
              + "|rather\\s++than|contrary\\s++to)\\b|n['’]t\\b");

  /** One line break of any kind, a CRLF counted once. */
  private static final Pattern LINE_BREAK = Pattern.compile("\\R");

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
   * paths. Findings, gaps and file summaries are never touched.
   */
  static ReviewResponse.Summary screen(
      ReviewResponse.Summary summary, boolean refuted, List<String> paths) {
    if (summary == null || !refuted || isBlank(summary.prPurpose())) {
      return summary;
    }
    var screened = withoutConformity(summary.prPurpose());
    if (!screened.cut()) {
      return summary;
    }
    return PurposeLead.openedFromPaths(
        PurposeLead.withPurpose(summary, screened.purpose()), screened.leadCut(), paths);
  }

  /**
   * {@code purpose} without the sentences holding a conformity claim; as it was when it has none.
   */
  private static Screened withoutConformity(String purpose) {
    var text = purpose.strip();
    var sentences = OverviewScreen.sentences(text);
    var spans = spansOf(text, sentences);
    var kept = new StringBuilder();
    var cut = false;
    var leadCut = false;
    var previous = -1;
    for (int at = 0; at < sentences.size(); at++) {
      var sentence = sentences.get(at);
      var screened = screened(sentence);
      if (screened == null) {
        log("cut purpose sentence", at, sentences.size());
        cut = true;
        leadCut |= at == 0;
        continue;
      }
      if (!screened.equals(sentence)) {
        log("cut the closing clause of purpose sentence", at, sentences.size());
        cut = true;
      }
      if (previous >= 0) {
        kept.append(widestBreak(text, spans, previous, at));
      }
      kept.append(screened);
      previous = at;
    }
    if (!cut) {
      return new Screened(purpose, false, false);
    }
    var lead = purpose.substring(0, purpose.length() - purpose.stripLeading().length());
    var tail = purpose.substring(purpose.stripTrailing().length());
    return new Screened(lead + kept + tail, true, leadCut);
  }

  /**
   * {@code sentence} without the clause that credits the change with what a source states, when
   * that clause closes the sentence and the facts before it stand on their own; {@code null} when
   * the sentence has to go; {@code sentence} itself when it holds no claim that closes it.
   */
  private static String screened(String sentence) {
    var masked = withoutCodeSpans(sentence);
    var claim = closingClaim(masked);
    if (claim == null || NEGATION.matcher(masked.substring(0, claim.start())).find()) {
      return sentence;
    }
    var clauseStart = clauseStart(masked, claim);
    if (clauseStart < 0) {
      return FREE_RELATIVE.matcher(masked.substring(0, claim.start())).find() ? null : sentence;
    }
    var factsEnd =
        TRAILING_BREAK.matcher(sentence.substring(0, clauseStart)).replaceFirst("").length();
    var facts = sentence.substring(0, factsEnd);
    if (!stands(facts) || !claims(masked.substring(0, factsEnd)).isEmpty()) {
      return null;
    }
    return facts + terminal(sentence.substring(claim.end()), facts);
  }

  /**
   * {@code text} with code spans blanked out, even a span that closes on a later line, every index
   * kept: punctuation inside a code span is code, never the dash or comma that opens a claim's
   * clause.
   */
  private static String withoutCodeSpans(String text) {
    var masked = text.toCharArray();
    for (int i = 0; i < masked.length; i++) {
      if (masked[i] != '`') {
        continue;
      }
      var close = text.indexOf('`', i + 1);
      if (close < 0) {
        continue;
      }
      for (int j = i; j <= close; j++) {
        masked[j] = ' ';
      }
      i = close;
    }
    return new String(masked);
  }

  /** The claim that closes {@code sentence}, or {@code null} when none does. */
  private static Claim closingClaim(String sentence) {
    var found = claims(sentence);
    if (found.isEmpty()) {
      return null;
    }
    var last = found.getLast();
    return CLOSING.matcher(sentence.substring(last.end())).matches() ? last : null;
  }

  /** Every claim of {@code text}, in the order they stand. */
  private static List<Claim> claims(String text) {
    var found = new ArrayList<Claim>();
    for (var pattern : List.of(ACTIVE, PASSIVE)) {
      var matcher = pattern.matcher(text);
      while (matcher.find()) {
        found.add(new Claim(matcher.start(), matcher.end()));
      }
    }
    found.sort(Comparator.comparingInt(Claim::start));
    return found;
  }

  /**
   * Where the clause {@code claim} sits in starts, or {@code -1} when nothing opens one before it.
   * The region runs to the claim's end, so the "as" a passive claim starts with opens its own
   * clause.
   */
  private static int clauseStart(String sentence, Claim claim) {
    var at = -1;
    var breaks = CLAUSE_BREAK.matcher(sentence).region(0, claim.end());
    while (breaks.find()) {
      at = breaks.start();
    }
    return at;
  }

  /** Whether {@code facts} state something on their own, so the sentence can end with them. */
  private static boolean stands(String facts) {
    return LETTER.matcher(facts).find()
        && !DANGLING.matcher(facts).find()
        && balanced(withoutCodeSpans(facts));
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

  /** Where each sentence of {@code sentences} sits in {@code text}, in order. */
  private static List<int[]> spansOf(String text, List<String> sentences) {
    var spans = new ArrayList<int[]>(sentences.size());
    var cursor = 0;
    for (var sentence : sentences) {
      var start = text.indexOf(sentence, cursor);
      spans.add(new int[] {start, start + sentence.length()});
      cursor = start + sentence.length();
    }
    return spans;
  }

  /**
   * The break with the most line breaks among those between sentence {@code from} and sentence
   * {@code to}; of equals, the last, so a paragraph break around a cut sentence stays.
   */
  private static String widestBreak(String text, List<int[]> spans, int from, int to) {
    String widest = null;
    for (int j = from; j < to; j++) {
      var gap = text.substring(spans.get(j)[1], spans.get(j + 1)[0]);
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
