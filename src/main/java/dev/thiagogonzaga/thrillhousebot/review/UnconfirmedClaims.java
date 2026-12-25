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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Cuts from "What this PR does" what the summary call says about its own checking (#1703): that a
 * claim of the PR description or a linked issue is unconfirmed, not shown or cannot be confirmed by
 * what it read, or is only the author's stated intent. On ThrillhouseBot-test#293 the paragraph
 * said a retry "is not shown by the changed files' declared names; treat it as the author's stated
 * intent only", directly above the section reporting that the retry is missing. A claim the change
 * does not back belongs to that section, which the call fills from the same evidence, and to the
 * findings.
 *
 * <p>The whole sentence goes, or only the clause that closes it when the text before says what the
 * change does. {@link HedgedSentence} says what is a hedge and what is left alone: a claim reported
 * without one ("The description says send now retries"), the same words about the author's own
 * product ("Marks unconfirmed bookings as expired"), and anything inside a code span or double
 * quotes, which this class masks. A Portuguese paragraph is read when the review is written in it
 * (#1653). Description gaps, which are worded this way on request, are never read here.
 */
final class UnconfirmedClaims {

  /** Text between double quotes on one line: someone else's words. */
  private static final Pattern QUOTED =
      Pattern.compile("(?<![\\p{L}\\p{N}])\"[^\"\\n]++\"|“[^”\\n]*+”");

  /** Blank lines, or a line break before a Markdown block, which end a sentence unmarked. */
  private static final Pattern BLOCK_BREAK =
      Pattern.compile(
          "(?>\\R)(?:(?:[ \\t]*+(?>\\R))++"
              + "|(?=[ \\t]*+(?:[-*+] |\\d{1,9}[.)] |#{1,6} |>|\\|)))");

  /** What marks a line as a list item, a heading or a quote. */
  private static final Pattern BLOCK_MARK =
      Pattern.compile("(?m)^[ \\t]*+(?:[-*+]|\\d{1,9}[.)]|#{1,6}|>)[ \\t]++");

  /** The number of a list item, whose period ends no sentence. */
  private static final Pattern ITEM_NUMBER = Pattern.compile("(?:^|\\R)[ \\t]*+\\d{1,9}[.)]\\z");

  private UnconfirmedClaims() {}

  /**
   * {@code summary} with those sentences and clauses cut from its purpose, read in the review's
   * {@code language}; the same instance when there was none, and {@code null} for {@code null}.
   * Each cut is recorded on {@code cuts}, and logged by its place when {@code cuts} logs (#1626).
   */
  static ReviewResponse.Summary screen(
      ReviewResponse.Summary summary, PurposeCuts cuts, String language) {
    if (summary == null || summary.prPurpose() == null || summary.prPurpose().isBlank()) {
      return summary;
    }
    var purpose = withoutHedges(summary.prPurpose(), cuts, language);
    return purpose.equals(summary.prPurpose())
        ? summary
        : PurposeLead.withPurpose(summary, purpose);
  }

  private static String withoutHedges(String purpose, PurposeCuts cuts, String language) {
    var text = purpose.strip();
    var masked = masked(text);
    var spans = sentences(text);
    var kept = new StringBuilder();
    var previous = -1;
    for (var at = 0; at < spans.size(); at++) {
      var span = spans.get(at);
      var sentence = text.substring(span[0], span[1]);
      var left = withoutHedge(sentence, masked.substring(span[0], span[1]), language);
      if (left == null) {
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

  /** {@code sentence} without its hedge, {@code null} when it goes, itself when it holds none. */
  private static String withoutHedge(String sentence, String masked, String language) {
    var left = HedgedSentence.withoutHedge(sentence, masked, HedgeLexicon.ENGLISH);
    return sentence.equals(left) && ReviewLanguage.isPortuguese(language)
        ? HedgedSentence.withoutHedge(sentence, masked, HedgeLexicon.PORTUGUESE)
        : left;
  }

  /**
   * {@code text} with every code span and quote as one long word, and every block mark as blanks,
   * each index kept.
   */
  private static String masked(String text) {
    var masked = text.toCharArray();
    CodeSpans.spans(text).forEach(span -> Arrays.fill(masked, span.start(), span.end(), 'x'));
    QUOTED
        .matcher(new String(masked))
        .results()
        .forEach(quote -> Arrays.fill(masked, quote.start(), quote.end(), 'x'));
    BLOCK_MARK
        .matcher(new String(masked))
        .results()
        .forEach(mark -> Arrays.fill(masked, mark.start(), mark.end(), ' '));
    return new String(masked);
  }

  /**
   * Where each sentence of {@code text} starts and ends: as {@link OverviewScreen#sentences} parts
   * them, and at a {@link #BLOCK_BREAK}, so a list item with no period is read on its own. The
   * number of a list item stays with its item.
   */
  private static List<int[]> sentences(String text) {
    var gaps = new TreeMap<Integer, Integer>();
    var parted = PurposeConformity.spansOf(text, OverviewScreen.sentences(text));
    for (var at = 1; at < parted.size(); at++) {
      gaps.put(parted.get(at - 1)[1], parted.get(at)[0]);
    }
    var code = CodeSpans.spans(text);
    BLOCK_BREAK
        .matcher(text)
        .results()
        .filter(found -> !CodeSpans.inside(found.start(), code))
        .forEach(found -> gaps.putIfAbsent(found.start(), found.end()));
    var spans = new ArrayList<int[]>();
    var from = 0;
    for (var gap : gaps.entrySet()) {
      var end = gap.getKey();
      if (end > from && !ITEM_NUMBER.matcher(text.substring(from, end)).find()) {
        spans.add(new int[] {from, end});
        from = gap.getValue();
      }
    }
    spans.add(new int[] {from, text.length()});
    return spans;
  }

  /** Each cut, by its place; the sentence is model text, never logged. */
  private static void log(String what, int at, int of) {
    Log.infof("Claim screen cut purpose %s %d of %d: UnconfirmedClaims", what, at + 1, of);
  }
}
