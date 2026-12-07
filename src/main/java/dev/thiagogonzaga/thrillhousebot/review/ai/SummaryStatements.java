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
package dev.thiagogonzaga.thrillhousebot.review.ai;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The statements of one summary that the summary verification call judges (#1078), each with the id
 * the call answers by, and the deterministic edit that removes the ones it reports contradicted.
 *
 * <ul>
 *   <li>{@code S<n>}: a sentence of the purpose paragraph. A contradicted one is cut from the
 *       paragraph; the rest of the text is left as it was.
 *   <li>{@code R<n>}: a walkthrough row's file summary. A contradicted one is removed, so the row
 *       shows the renderer's own text for a file with no summary.
 *   <li>{@code D<n>}: a line of the diagram that draws a node or an edge. One contradicted line
 *       drops the whole diagram, since a diagram with a line taken out no longer shows the flow it
 *       claims to.
 * </ul>
 *
 * <p>On the head the previous round reviewed, that round's file summaries ride along as further
 * {@code R<n>} rows, numbered after this summary's own and sent after its diagram lines, so the cap
 * takes them first (#1627). They are judged in the same call, and only so: naming one removes
 * nothing from this summary, and the caller carries only the earlier rows the call read and did not
 * name ({@link #earlierJudged}, {@link #earlierNamed}).
 *
 * <p>The call only names ids; which text an id covers, and what happens to it, is decided here.
 */
public final class SummaryStatements {

  /** The most statements one call judges; the rest are kept as they are. */
  static final int MAX_STATEMENTS = 150;

  /** The longest statement text sent; a longer one is sent cut and judged on what is shown. */
  static final int MAX_STATEMENT_CHARS = 600;

  /**
   * Where one sentence of the purpose paragraph ends: a line break, or a space after a full stop,
   * question or exclamation mark (and any closing quote or bracket) when the next word does not
   * start in lower case or with a digit. "e.g. the cache" and "version 1.5" stay one sentence.
   * Spaces before a line break stay with the sentence and are stripped from its text. A break
   * inside a code span ends nothing ({@link #addSentences}): the purpose is posted on one line, so
   * the span is code across it, and a cut there would leave half of it (#1667).
   */
  private static final Pattern SENTENCE_BREAK =
      Pattern.compile("\\R\\s*+|(?<=[.!?][\"'”’)\\]]?)[ \\t]++(?=[^\\p{Ll}\\p{N}\\s])");

  /**
   * First words of diagram lines that only name the diagram type or declare layout or style: they
   * state nothing about the code. A type such as {@code sequenceDiagram} is matched by its ending.
   */
  private static final Set<String> SCAFFOLD_WORDS =
      Set.of(
          "graph",
          "flowchart",
          "direction",
          "subgraph",
          "classdef",
          "class",
          "style",
          "linkstyle",
          "click");

  /** Diagram lines that are only these words: a block's end and an unwrapped fence's tag. */
  private static final Set<String> SCAFFOLD_LINES = Set.of("end", "mermaid");

  private static final Pattern WHITESPACE = Pattern.compile("\\s+");

  /** One line break of any kind, a CRLF counted once. */
  private static final Pattern LINE_BREAK = Pattern.compile("\\R");

  /** One statement: its id, what kind of text it is, and where that text sits. */
  record Statement(String id, Kind kind, int index, int start, int end, String text) {}

  /** The three kinds of summary text the call judges. */
  enum Kind {
    SENTENCE("S"),
    ROW("R"),
    DIAGRAM("D"),
    /** A file summary of the previous round, numbered among the rows. */
    EARLIER_ROW("R");

    private final String prefix;

    Kind(String prefix) {
      this.prefix = prefix;
    }
  }

  private final ReviewResponse.Summary summary;
  private final List<Statement> statements;

  /** The previous round's file summaries the earlier rows are taken from, by index. */
  private final List<ReviewResponse.FileSummary> earlier;

  /** Every sentence of the purpose paragraph, judged or past the cap, to rebuild it from. */
  private final List<Statement> sentences;

  private SummaryStatements(
      ReviewResponse.Summary summary,
      List<ReviewResponse.FileSummary> earlier,
      List<Statement> unnumbered) {
    this.summary = summary;
    this.earlier = earlier;
    var found = numbered(unnumbered);
    this.statements =
        List.copyOf(found.size() > MAX_STATEMENTS ? found.subList(0, MAX_STATEMENTS) : found);
    this.sentences = found.stream().filter(s -> s.kind() == Kind.SENTENCE).toList();
  }

  /** A copy of {@code from} judging only {@code statements}, already numbered and capped. */
  private SummaryStatements(SummaryStatements from, List<Statement> statements) {
    this.summary = from.summary;
    this.earlier = from.earlier;
    this.statements = List.copyOf(statements);
    this.sentences = from.sentences;
  }

  /**
   * The statements of {@code summary}: every sentence of its purpose paragraph, every non-blank
   * file summary, and, when {@code withDiagram}, every diagram line that draws something. At most
   * {@link #MAX_STATEMENTS}, sentences first, then rows, then diagram lines.
   */
  static SummaryStatements of(ReviewResponse.Summary summary, boolean withDiagram) {
    return of(summary, withDiagram, List.of());
  }

  /**
   * The statements of {@code summary} as {@link #of(ReviewResponse.Summary, boolean)} lists them,
   * then a row for each of {@code earlier}, the previous round's file summaries, that says
   * something and is not one of {@code summary}'s own rows word for word (that row's verdict is its
   * verdict). The cap counts this summary's statements first.
   */
  static SummaryStatements of(
      ReviewResponse.Summary summary,
      boolean withDiagram,
      List<ReviewResponse.FileSummary> earlier) {
    var found = new ArrayList<Statement>();
    var earlierRows =
        earlier == null ? List.<ReviewResponse.FileSummary>of() : List.copyOf(earlier);
    if (summary == null) {
      return new SummaryStatements(null, earlierRows, found);
    }
    addSentences(found, summary.prPurpose());
    var own = new HashSet<String>();
    var files = summary.fileSummaries();
    for (int i = 0; i < files.size(); i++) {
      var text = rowText(files.get(i));
      if (text != null) {
        own.add(text);
        add(found, Kind.ROW, i, 0, 0, text);
      }
    }
    if (withDiagram) {
      addDiagramLines(found, summary.walkthroughDiagram());
    }
    for (int i = 0; i < earlierRows.size(); i++) {
      var entry = earlierRows.get(i);
      var text = rowText(entry);
      if (text != null && !own.contains(text)) {
        add(found, Kind.EARLIER_ROW, i, 0, 0, text);
      }
    }
    return new SummaryStatements(summary, earlierRows, found);
  }

  /** A file summary as a row reads it, {@code path: summary}; {@code null} when it says nothing. */
  private static String rowText(ReviewResponse.FileSummary entry) {
    if (entry.summary() == null || entry.summary().isBlank()) {
      return null;
    }
    var path = entry.path() == null ? "" : entry.path().strip();
    return path + ": " + entry.summary().strip();
  }

  /**
   * The first sentence of {@code purpose} as the call reads it, cut to {@link #MAX_STATEMENT_CHARS}
   * as it is sent; {@code null} when the purpose holds none (#1626).
   */
  public static String firstSentence(String purpose) {
    var found = new ArrayList<Statement>();
    addSentences(found, purpose);
    return found.isEmpty() ? null : found.getFirst().text();
  }

  private static void addSentences(List<Statement> found, String purpose) {
    if (purpose == null || purpose.isBlank()) {
      return;
    }
    var spans = CodeSpans.spans(purpose);
    var breaks = SENTENCE_BREAK.matcher(purpose);
    int start = 0;
    while (start < purpose.length()) {
      int end = breakAfter(breaks, start, spans);
      int next = end < purpose.length() ? Math.max(breaks.end(), end + 1) : end;
      // The sentence's own text, without the whitespace at either end: it starts with the first
      // character that is not whitespace, so its first occurrence in the span is where it sits.
      var span = purpose.substring(start, end);
      var text = span.strip();
      if (!text.isEmpty()) {
        int from = start + span.indexOf(text);
        add(found, Kind.SENTENCE, 0, from, from + text.length(), text);
      }
      start = next;
    }
  }

  /**
   * Where the first {@link #SENTENCE_BREAK} from {@code from} on that falls outside every one of
   * {@code spans} starts, {@code breaks} left on it; the text's length when there is none.
   */
  private static int breakAfter(Matcher breaks, int from, List<CodeSpans.Span> spans) {
    var at = from;
    // A break is never empty, so each search starts past the last.
    while (breaks.find(at)) {
      if (!CodeSpans.inside(breaks.start(), spans)) {
        return breaks.start();
      }
      at = breaks.end();
    }
    return breaks.regionEnd();
  }

  private static void addDiagramLines(List<Statement> found, String diagram) {
    if (diagram == null || diagram.isBlank()) {
      return;
    }
    var lines = diagram.strip().lines().toList();
    // The type line ("flowchart TD") and any fence around the source state nothing.
    for (int i = 0; i < lines.size(); i++) {
      var line = lines.get(i).strip();
      if (!line.isEmpty() && !isScaffold(line)) {
        add(found, Kind.DIAGRAM, i, 0, 0, line);
      }
    }
  }

  /** Whether a diagram line only fences the source, names its type or sets layout or style. */
  private static boolean isScaffold(String line) {
    var lower = line.toLowerCase(Locale.ROOT);
    if (lower.startsWith("%%") || lower.startsWith("```") || SCAFFOLD_LINES.contains(lower)) {
      return true;
    }
    var first = WHITESPACE.split(lower, 2)[0];
    return SCAFFOLD_WORDS.contains(first)
        || first.endsWith("diagram")
        || first.endsWith("diagram-v2");
  }

  /** Adds a statement with no id yet; {@link #numbered} gives every statement its id at once. */
  private static void add(
      List<Statement> found, Kind kind, int index, int start, int end, String text) {
    var shown = text.length() > MAX_STATEMENT_CHARS ? text.substring(0, MAX_STATEMENT_CHARS) : text;
    found.add(new Statement(null, kind, index, start, end, shown));
  }

  /**
   * {@code found} with each statement's id: its kind's prefix and its place among the statements of
   * that prefix, so an earlier row is numbered after this summary's own rows.
   */
  private static List<Statement> numbered(List<Statement> found) {
    var counts = new HashMap<String, Integer>();
    var numbered = new ArrayList<Statement>(found.size());
    for (var s : found) {
      int n = counts.merge(s.kind().prefix, 1, Integer::sum);
      numbered.add(
          new Statement(s.kind().prefix + n, s.kind(), s.index(), s.start(), s.end(), s.text()));
    }
    return numbered;
  }

  /** The statements, in id order within each kind. */
  List<Statement> statements() {
    return statements;
  }

  /**
   * Whether the summary itself has nothing to check. Earlier rows alone are no reason for a call:
   * they ride along on a call this summary's own statements make.
   */
  boolean isEmpty() {
    return statements.stream().allMatch(s -> s.kind() == Kind.EARLIER_ROW);
  }

  /** The earlier file summaries the call is sent, each once, in the order given. */
  List<ReviewResponse.FileSummary> earlierJudged() {
    return earlierOf(statements);
  }

  /** The earlier file summaries among {@code contradicted}, the ids {@link #cuttable} allows. */
  List<ReviewResponse.FileSummary> earlierNamed(Set<String> contradicted) {
    return earlierOf(
        statements.stream()
            .filter(s -> contradicted.contains(s.id().toUpperCase(Locale.ROOT)))
            .toList());
  }

  private List<ReviewResponse.FileSummary> earlierOf(List<Statement> of) {
    return of.stream()
        .filter(s -> s.kind() == Kind.EARLIER_ROW)
        .map(s -> earlier.get(s.index()))
        .toList();
  }

  /** The statements as the call reads them: one {@code [id] text} line each. */
  String render() {
    var sb = new StringBuilder();
    for (var statement : statements) {
      sb.append(line(statement));
    }
    return sb.toString();
  }

  /**
   * One statement as the call reads it: {@code [id] text} and a line break. A line break of any
   * kind inside it, which a sentence holds only inside a code span, is read as a blank.
   */
  static String line(Statement statement) {
    return "["
        + statement.id()
        + "] "
        + LINE_BREAK.matcher(statement.text()).replaceAll(" ")
        + "\n";
  }

  /** The earlier rows among the statements, in the order they are sent. */
  List<Statement> earlierStatements() {
    return statements.stream().filter(s -> s.kind() == Kind.EARLIER_ROW).toList();
  }

  /**
   * These statements with only the first {@code count} earlier rows, the others left unsent and so
   * unjudged; this summary's own statements and every id stay as they are.
   */
  SummaryStatements withEarlier(int count) {
    var kept = new ArrayList<Statement>(statements.size());
    int earlierKept = 0;
    for (var statement : statements) {
      if (statement.kind() != Kind.EARLIER_ROW) {
        kept.add(statement);
      } else if (earlierKept < count) {
        kept.add(statement);
        earlierKept++;
      }
    }
    return new SummaryStatements(this, kept);
  }

  /** Where the call says the evidence against a statement comes from. */
  enum Source {
    DIFF,
    FINDING;

    /**
     * The source an answer names: {@code "diff"}, in any case and with blanks around it, is the
     * diff; anything else, a missing value included, is read as a finding, the weaker evidence.
     */
    static Source of(String value) {
      return value != null && "diff".equalsIgnoreCase(value.strip()) ? DIFF : FINDING;
    }
  }

  /**
   * The ids of {@code contradicted} (id to the source of its evidence) this class lets the call
   * cut. A row or diagram line goes on either source. A purpose sentence goes only on evidence from
   * the diff: on rc8 a single low-confidence finding about one edge case cut the only "What this PR
   * does" sentence (session 7451), and a finding reports a case the change mishandles, not that the
   * statement of what it does is false. And the purpose is never cut down to nothing: when every
   * one of its sentences would go, all of them stay.
   */
  Set<String> cuttable(Map<String, Source> contradicted) {
    var allowed = new LinkedHashSet<String>();
    var sentencesCut = new HashSet<String>();
    for (var statement : statements) {
      var source = contradicted.get(statement.id());
      if (source == null) {
        continue;
      }
      if (statement.kind() != Kind.SENTENCE) {
        allowed.add(statement.id());
      } else if (source == Source.DIFF) {
        sentencesCut.add(statement.id());
      }
    }
    if (sentencesCut.size() < sentences.size()) {
      allowed.addAll(sentencesCut);
    }
    return allowed;
  }

  /**
   * The summary with every statement {@code contradicted} names removed: the sentences cut from the
   * purpose paragraph, the rows' file summaries dropped, and the diagram dropped when any of its
   * lines is named. An id that names no statement is ignored, and with nothing to remove the
   * summary is returned as it is.
   */
  ReviewResponse.Summary without(Set<String> contradicted) {
    if (summary == null || contradicted.isEmpty()) {
      return summary;
    }
    // An earlier row is not part of this summary: naming it removes nothing here.
    var named =
        statements.stream()
            .filter(s -> s.kind() != Kind.EARLIER_ROW)
            .filter(s -> contradicted.contains(s.id().toUpperCase(Locale.ROOT)))
            .toList();
    if (named.isEmpty()) {
      return summary;
    }
    var purpose = summary.prPurpose();
    var cutSentences =
        named.stream().filter(s -> s.kind() == Kind.SENTENCE).collect(Collectors.toSet());
    if (!cutSentences.isEmpty()) {
      purpose = withoutSentences(purpose, sentences, cutSentences);
    }
    var cutRows =
        named.stream()
            .filter(s -> s.kind() == Kind.ROW)
            .map(Statement::index)
            .collect(Collectors.toSet());
    var files = new ArrayList<ReviewResponse.FileSummary>();
    for (int i = 0; i < summary.fileSummaries().size(); i++) {
      if (!cutRows.contains(i)) {
        files.add(summary.fileSummaries().get(i));
      }
    }
    var diagram =
        named.stream().anyMatch(s -> s.kind() == Kind.DIAGRAM)
            ? null
            : summary.walkthroughDiagram();
    return new ReviewResponse.Summary(
        summary.totalFindings(),
        summary.critical(),
        summary.high(),
        summary.medium(),
        summary.low(),
        summary.overallAssessment(),
        purpose,
        summary.descriptionGaps(),
        summary.suggestedLabels(),
        files,
        diagram,
        summary.addressedGaps());
  }

  /**
   * {@code purpose} with the {@code cut} sentences taken out. The sentences left keep their own
   * text, and two that were apart are joined by the widest break that stood between them, so a line
   * or paragraph break around a cut sentence stays; {@code null} when no sentence is left.
   */
  private static String withoutSentences(
      String purpose, List<Statement> sentences, Set<Statement> cut) {
    var kept = new StringBuilder();
    int previous = -1;
    for (int i = 0; i < sentences.size(); i++) {
      var sentence = sentences.get(i);
      if (cut.contains(sentence)) {
        continue;
      }
      if (previous >= 0) {
        kept.append(widestBreak(purpose, sentences, previous, i));
      }
      kept.append(purpose, sentence.start(), sentence.end());
      previous = i;
    }
    return previous < 0 ? null : kept.toString();
  }

  /**
   * The break with the most line breaks among those between sentence {@code from} and sentence
   * {@code to}; of equals, the last.
   */
  private static String widestBreak(String purpose, List<Statement> sentences, int from, int to) {
    String widest = null;
    for (int j = from; j < to; j++) {
      var gap = purpose.substring(sentences.get(j).end(), sentences.get(j + 1).start());
      if (widest == null || lineBreaks(gap) >= lineBreaks(widest)) {
        widest = gap;
      }
    }
    return widest;
  }

  /** The line breaks of {@code text}, read as {@link #SENTENCE_BREAK} reads them (#1626). */
  private static long lineBreaks(String text) {
    return LINE_BREAK.matcher(text).results().count();
  }
}
