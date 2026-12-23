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
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The clauses of a finding's description that quote the line the finding was moved off (#1706). A
 * {@code file:line} mention of that line in such a clause names the code really on it, so {@link
 * LineMentions} leaves it as written.
 *
 * <p>A clause quotes the old line when one of its code spans is on that line and nowhere on the
 * code the finding was moved to. A quote found on both says nothing, and the mention is moved: the
 * code is on the line it then names too. One clause may hold quotes of both, and the mention stays:
 * a mention wrongly moved cites a line for code it does not hold, and nothing records the number it
 * had, while one wrongly kept is the number the model wrote, for code that is on that line.
 *
 * <p>A quote is compared by its words and marks, so spacing does not count, a part of the line is
 * enough, and a word matches only a whole word. Code left out as "…" or "..." is skipped. A quote
 * of fewer than {@value #MIN_QUOTE_CHARS} characters, such as a closing brace, says nothing.
 */
final class QuotedLineClauses {

  /** Characters a quote needs, blanks and elisions aside, to say which line it is from. */
  static final int MIN_QUOTE_CHARS = 6;

  /** What may end a clause; a period is then read by {@link SentenceBreaks}. */
  private static final Pattern CLAUSE_MARK = Pattern.compile("[.;!?](?=\\s)|\\R");

  /** A word, or a mark that is part of none. */
  private static final Pattern TOKEN = Pattern.compile("[\\p{L}\\p{N}_$]++|[^\\s\\p{Z}]");

  /** Where a quote leaves code out. */
  private static final Pattern ELISION = Pattern.compile("…|\\.\\.\\.");

  /** Where each clause that quotes the old line ends, by where it starts. */
  private final TreeMap<Integer, Integer> clauses = new TreeMap<>();

  /**
   * @param text the description
   * @param oldLine the text of the line the finding was moved off
   * @param newCode the code the finding was moved onto
   */
  QuotedLineClauses(String text, String oldLine, String newCode) {
    var spans = CodeSpans.spansByLine(text);
    var bounds = clauseBounds(text, spans);
    var oldTokens = tokens(oldLine);
    var newTokens = tokens(newCode);
    for (var span : spans) {
      var quote = text.substring(span.content(), span.contentEnd());
      if (quotes(quote, oldTokens) && !quotes(quote, newTokens)) {
        clauses.put(bounds.floor(span.start()), bounds.ceiling(span.end()));
      }
    }
  }

  /** Whether the clause around the position {@code at} quotes the old line. */
  boolean contain(int at) {
    var clause = clauses.floorEntry(at);
    return clause != null && at < clause.getValue();
  }

  /** Where the clauses of {@code text} start and end: a mark inside quoted code ends none. */
  private static TreeSet<Integer> clauseBounds(String text, List<Span> spans) {
    var bounds = new TreeSet<>(List.of(0, text.length()));
    var marks = CLAUSE_MARK.matcher(text);
    while (marks.find()) {
      var ends =
          text.charAt(marks.start()) != '.' || SentenceBreaks.endsSentenceAt(text, marks.end());
      if (ends && !CodeSpans.inside(marks.start(), spans)) {
        bounds.add(marks.end());
      }
    }
    return bounds;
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
