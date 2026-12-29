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
import dev.thiagogonzaga.thrillhousebot.review.ai.CodeSpans.Span;
import dev.thiagogonzaga.thrillhousebot.review.ai.SentenceBreaks;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * The quotes in a finding's description that tell the line the finding was moved off from the code
 * it was moved to (#1706), so {@link LineMentions} leaves a {@code file:line} mention that names
 * the old line's code as written.
 *
 * <p>A quote is a code span that is on one of the two and not on the other. In the clause of a
 * mention, the nearest one says which of the two the mention names, and on a tie it names the old
 * line. A mention with none in its clause stays when another one of the text names the old line and
 * none names the new code, since one text numbers its lines one way, and is moved otherwise.
 *
 * <p>Neither mistake is free. A mention wrongly moved cites a line for code it does not hold, and
 * only the log still has the number the model wrote. A mention wrongly kept does the same when the
 * model had miscounted: it names the new line's code by the old line's number. Nearness is a guess,
 * and "`new code` feeds Foo.java:42, which then tests `old code`" is read wrong.
 *
 * <p>A quote is compared by its words and marks, so spacing does not count, a part of the line is
 * enough, and a word matches only a whole word. Code left out as "…" or "..." is skipped. A quote
 * of fewer than {@value #MIN_QUOTE_CHARS} characters, such as a closing brace, says nothing.
 */
final class QuotedLineClauses {

  /** Characters a quote needs, blanks and elisions aside, to say which line it is from. */
  static final int MIN_QUOTE_CHARS = 6;

  /**
   * What may end a clause, with the brackets, quotes and emphasis that close after it; a period is
   * then read by {@link SentenceBreaks}.
   */
  private static final Pattern CLAUSE_MARK = Pattern.compile("[.;!?][)\\]}\"'”’»*_]*+(?=\\s)|\\R");

  /** A word, or a mark that is part of none. */
  private static final Pattern TOKEN = Pattern.compile("[\\p{L}\\p{N}_$]++|[^\\s\\p{Z}]");

  /** Where a quote leaves code out. */
  private static final Pattern ELISION = Pattern.compile("…|\\.\\.\\.");

  private static final String ETC = "etc";

  /** How far a line is quoted from a mention when its clause does not quote it. */
  private static final int NOT_QUOTED = Integer.MAX_VALUE;

  /** A code span that is on one of the two lines only, by where it starts. */
  private final TreeMap<Integer, Quote> quotes = new TreeMap<>();

  /** Where the clauses start and end. */
  private final TreeSet<Integer> bounds;

  private record Quote(int start, int end, boolean ofOldLine) {}

  /** What the quotes in a mention's clause say it names. */
  private enum Named {
    OLD_LINE,
    NEW_CODE,
    UNKNOWN
  }

  /**
   * @param text the description
   * @param oldLine the text of the line the finding was moved off
   * @param newCode the code the finding was moved onto
   */
  QuotedLineClauses(String text, String oldLine, String newCode) {
    var spans = CodeSpans.spansByLine(text);
    bounds = clauseBounds(text, spans);
    var oldTokens = tokens(oldLine);
    var newTokens = tokens(newCode);
    for (var span : spans) {
      var code = text.substring(span.content(), span.contentEnd());
      var ofOldLine = quotes(code, oldTokens);
      if (ofOldLine != quotes(code, newTokens)) {
        quotes.put(span.start(), new Quote(span.start(), span.end(), ofOldLine));
      }
    }
  }

  /** Those of {@code mentions}, every mention of the old line in the description, to be moved. */
  List<MatchResult> toMove(List<MatchResult> mentions) {
    var named = mentions.stream().map(this::named).toList();
    var unknownStays = named.contains(Named.OLD_LINE) && !named.contains(Named.NEW_CODE);
    return IntStream.range(0, mentions.size())
        .filter(
            at ->
                named.get(at) == Named.NEW_CODE
                    || (named.get(at) == Named.UNKNOWN && !unknownStays))
        .mapToObj(mentions::get)
        .toList();
  }

  private Named named(MatchResult mention) {
    var clause =
        quotes.subMap(bounds.floor(mention.start()), bounds.higher(mention.start())).values();
    var toOldLine = distance(mention, clause, true);
    var toNewCode = distance(mention, clause, false);
    if (toOldLine == NOT_QUOTED && toNewCode == NOT_QUOTED) {
      return Named.UNKNOWN;
    }
    return toOldLine <= toNewCode ? Named.OLD_LINE : Named.NEW_CODE;
  }

  /** Characters from {@code mention} to the nearest quote in {@code clause} of the line asked. */
  private static int distance(MatchResult mention, Collection<Quote> clause, boolean ofOldLine) {
    return clause.stream()
        .filter(quote -> quote.ofOldLine() == ofOldLine)
        .mapToInt(quote -> Math.max(quote.start() - mention.end(), mention.start() - quote.end()))
        .min()
        .orElse(NOT_QUOTED);
  }

  /** Where the clauses of {@code text} start and end: a mark inside quoted code ends none. */
  private static TreeSet<Integer> clauseBounds(String text, List<Span> spans) {
    var ends = new TreeSet<>(List.of(0, text.length()));
    var marks = CLAUSE_MARK.matcher(text);
    while (marks.find()) {
      if (!CodeSpans.inside(marks.start(), spans) && !abbreviates(text, marks.start())) {
        ends.add(marks.end());
      }
    }
    return ends;
  }

  /**
   * Whether the mark at {@code at} is the period of an abbreviation a clause goes on after, such as
   * "e.g."; "etc." is read as the end of one, since it closes a list more often than not.
   */
  private static boolean abbreviates(String text, int at) {
    return SentenceBreaks.closesAbbreviation(text, at + 1)
        && !text.regionMatches(true, at - ETC.length(), ETC, 0, ETC.length());
  }

  private static boolean quotes(String quote, String codeTokens) {
    var parts = Arrays.stream(ELISION.split(quote)).map(QuotedLineClauses::tokens).toList();
    var chars = parts.stream().mapToInt(part -> part.replace(" ", "").length()).sum();
    return chars >= MIN_QUOTE_CHARS && parts.stream().allMatch(codeTokens::contains);
  }

  /** The words and marks of {@code code} in order, each with a blank on both sides. */
  private static String tokens(String code) {
    var out = new StringBuilder(" ");
    TOKEN.matcher(code).results().forEach(token -> out.append(token.group()).append(' '));
    return out.toString();
  }
}
