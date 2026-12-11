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

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The instructions a Dockerfile's lines hold (#1631): the line each instruction starts on, its
 * keyword and its last line, with a continuation and a heredoc body read as part of the instruction
 * they continue. A comment or blank line inside a continuation belongs to it, as Docker reads it;
 * outside one, it belongs to no instruction. A line continues when it ends in the escape character:
 * {@code \}, or the one an {@code escape} parser directive at the top of the file names ({@code #
 * escape=`}); either, when the lines held do not show the file's top.
 *
 * <p>Lines are read in runs of consecutive numbers. An instruction that a missing line, or the end
 * of lines that stop before the file does, cuts off is open: what it holds past that point is not
 * known. A run that begins after a missing line is read as starting an instruction, the only thing
 * its own lines can tell.
 */
final class DockerInstructions {

  /** The line number of no instruction: a blank or comment line outside one, or a line not held. */
  static final int NONE = 0;

  /** A heredoc opener; group 1 marks a body whose terminator may be indented with tabs. */
  private static final Pattern HEREDOC = Pattern.compile("<<(-?)([\"']?)([A-Za-z_]\\w{0,64}+)\\2");

  private static final Pattern LEADING_TABS = Pattern.compile("^\\t++");

  /** The instructions whose heredocs Docker reads as bodies. */
  private static final Set<String> HEREDOC_INSTRUCTIONS = Set.of("RUN", "COPY", "ADD");

  /** A parser directive, {@code # escape=`}; group 1 is its name, group 2 its value. */
  private static final Pattern DIRECTIVE =
      Pattern.compile("#[ \\t]*+([A-Za-z]++)[ \\t]*+=[ \\t]*+(\\S++)[ \\t]*+");

  /** The parser directives Docker reads; a line that is none of them ends them. */
  private static final Set<String> DIRECTIVES = Set.of("syntax", "escape", "check");

  /** The escape characters a Dockerfile can name, either of which may continue a line. */
  private static final String ESCAPES = "\\`";

  private final Map<Integer, Integer> startOf = new HashMap<>();
  private final Map<Integer, Integer> endOf = new HashMap<>();
  private final Map<Integer, String> keywordOf = new HashMap<>();
  private final Set<Integer> open = new HashSet<>();

  /** The characters a line ends in to continue its instruction: the file's escape character. */
  private final String continuationMarks;

  private DockerInstructions(String continuationMarks) {
    this.continuationMarks = continuationMarks;
  }

  /** A heredoc body's terminator, and whether it may follow tabs. */
  private record Heredoc(String word, boolean tabs) {

    boolean endsWith(String line) {
      var text = tabs ? LEADING_TABS.matcher(line).replaceFirst("") : line;
      return text.stripTrailing().equals(word);
    }
  }

  /**
   * The instructions of {@code lines}, numbered as in the file, where {@code reachesEnd} says
   * whether the last line held is the file's last.
   */
  static DockerInstructions of(NavigableMap<Integer, String> lines, boolean reachesEnd) {
    var parser = new Parser(escapeCharacters(lines));
    lines.forEach(parser::accept);
    return parser.finish(reachesEnd);
  }

  /**
   * The characters a line of {@code lines} can end in to continue its instruction: the escape
   * character the parser directives at the top of the file name, {@code \} when they name none, and
   * either when the lines held stop before the directives end. A directive after any other line, an
   * unknown one included, is a comment, as Docker reads it.
   */
  private static String escapeCharacters(NavigableMap<Integer, String> lines) {
    for (int line = 1; lines.containsKey(line); line++) {
      var directive = DIRECTIVE.matcher(lines.get(line));
      if (!directive.matches()
          || !DIRECTIVES.contains(directive.group(1).toLowerCase(Locale.ROOT))) {
        return "\\";
      }
      var value = directive.group(2);
      if ("escape".equalsIgnoreCase(directive.group(1))) {
        return ESCAPES.contains(value) ? value : ESCAPES;
      }
    }
    return ESCAPES;
  }

  /** Reads lines in order, one instruction at a time. */
  private static final class Parser {

    private final DockerInstructions parsed;
    private final Deque<Heredoc> heredocs = new ArrayDeque<>();

    /** The characters a line ends in to continue its instruction. */
    private final String continuationMarks;

    private int start = NONE;
    private boolean continued;
    private int previous = NONE;

    Parser(String continuationMarks) {
      this.continuationMarks = continuationMarks;
      this.parsed = new DockerInstructions(continuationMarks);
    }

    void accept(int line, String text) {
      if (start != NONE && line != previous + 1) {
        parsed.open.add(start);
        start = NONE;
      }
      previous = line;
      if (start == NONE && !begins(line, text)) {
        return;
      }
      parsed.startOf.put(line, start);
      parsed.endOf.put(start, line);
      if (line == start || (continued && !blankOrComment(text))) {
        continued = continues(text);
        openHeredocs(text);
      } else if (!continued && heredocs.getFirst().endsWith(text)) {
        heredocs.removeFirst();
      }
      if (!continued && heredocs.isEmpty()) {
        start = NONE;
      }
    }

    /** Starts an instruction on {@code line}, unless it is a blank or comment line. */
    private boolean begins(int line, String text) {
      if (blankOrComment(text)) {
        return false;
      }
      start = line;
      continued = false;
      heredocs.clear();
      parsed.keywordOf.put(line, keyword(text));
      return true;
    }

    /** Queues the heredoc bodies a line of an instruction that takes them opens. */
    private void openHeredocs(String text) {
      if (HEREDOC_INSTRUCTIONS.contains(parsed.keywordOf.get(start))) {
        var opener = HEREDOC.matcher(text);
        while (opener.find()) {
          heredocs.add(new Heredoc(opener.group(3), !opener.group(1).isEmpty()));
        }
      }
    }

    DockerInstructions finish(boolean reachesEnd) {
      if (start != NONE && !reachesEnd) {
        parsed.open.add(start);
      }
      return parsed;
    }

    /**
     * Whether {@code text}, a line of an instruction that is not blank, ends in an escape
     * character, continuing the instruction.
     */
    private boolean continues(String text) {
      var stripped = text.stripTrailing();
      return continuationMarks.indexOf(stripped.charAt(stripped.length() - 1)) >= 0;
    }

    private static boolean blankOrComment(String text) {
      var stripped = text.strip();
      return stripped.isEmpty() || stripped.startsWith("#");
    }

    /**
     * The first word of {@code text}, a line that is not blank, upper-cased and without an escape
     * character glued to it ({@code ARG\}): the keyword of the instruction it starts.
     */
    private String keyword(String text) {
      var stripped = text.strip();
      int blank = 0;
      while (blank < stripped.length() && !Character.isWhitespace(stripped.charAt(blank))) {
        blank++;
      }
      boolean glued = continuationMarks.indexOf(stripped.charAt(blank - 1)) >= 0;
      return stripped.substring(0, glued ? blank - 1 : blank).toUpperCase(Locale.ROOT);
    }
  }

  /**
   * {@code text}, a line of an instruction that is not blank, without the escape character it ends
   * in to continue the instruction, the rest kept as written: Docker joins an instruction's lines
   * so, the next line's leading blanks and all.
   */
  String withoutContinuation(String text) {
    var stripped = text.stripTrailing();
    return continuationMarks.indexOf(stripped.charAt(stripped.length() - 1)) >= 0
        ? stripped.substring(0, stripped.length() - 1)
        : text;
  }

  /** The line the instruction holding {@code line} starts on, or {@link #NONE}. */
  int startOf(int line) {
    return startOf.getOrDefault(line, NONE);
  }

  /**
   * The keyword, upper-cased, of the instruction that starts on {@code start}; empty for a line no
   * instruction starts on.
   */
  String keyword(int start) {
    return keywordOf.getOrDefault(start, "");
  }

  /** The last line held of the instruction that starts on {@code start}. */
  int end(int start) {
    return endOf.get(start);
  }

  /** Whether a missing line cuts off the instruction that starts on {@code start}. */
  boolean open(int start) {
    return open.contains(start);
  }
}
