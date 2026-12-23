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

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * What the declaration rail a carried stand-in finding is held to reads of a file (#1631, {@link
 * StandInLines#copiedVariablesDeclaredInView}): how far the lines held run unbroken from the first,
 * and the first line that declares each variable. Worked out in one pass down the lines, once for
 * each view of a file ({@link StandInFile.View#declarations}), so a review pays for it once a file
 * whatever the number of findings on it.
 */
final class StandInDeclarations {

  /**
   * Lines the pass has stepped over, for tests that pin one pass a view whatever the number of
   * findings. Counted, never read, in production.
   */
  static final AtomicLong LINES_VISITED = new AtomicLong();

  /** The last line of the run the view holds from line 1 without a gap; 0 when it lacks line 1. */
  private final int lastUnbroken;

  /**
   * By variable, lower-cased, the first line of the run from line 1 that declares it: a line on
   * which the copy check reads an assignment to it ({@link StandInFile.View#assignments}, {@link
   * StandInFile.View#spacedAssignments}), or, in a Dockerfile, an instruction that is a bare {@code
   * ARG} of it.
   */
  private final Map<String, Integer> firstDeclaration;

  private StandInDeclarations(int lastUnbroken, Map<String, Integer> firstDeclaration) {
    this.lastUnbroken = lastUnbroken;
    this.firstDeclaration = firstDeclaration;
  }

  /**
   * The declarations {@code view}, the lines of a file that is a Dockerfile when {@code dockerfile}
   * says so, holds on the run from line 1. A line past a gap is not read: a copy below the gap
   * fails the rail on the gap alone. Each line is parsed through the file's budget ({@link
   * StandInFile.View#parse}), and the first the budget cannot parse ends the run as a gap does; a
   * view past the budget ({@link StandInFile.View#withinJudgingBudget}) holds no run at all.
   */
  static StandInDeclarations of(StandInFile.View view, boolean dockerfile) {
    var first = new HashMap<String, Integer>();
    int last = 0;
    if (!view.withinJudgingBudget()) {
      return new StandInDeclarations(last, first);
    }
    for (var entry : view.lines().entrySet()) {
      LINES_VISITED.incrementAndGet();
      int line = entry.getKey();
      if (line != last + 1 || !view.parse(line)) {
        break;
      }
      last = line;
      Stream.concat(view.assignments(line).stream(), view.spacedAssignments(line).stream())
          .forEach(assignment -> first.putIfAbsent(assignment.key(), line));
      if (dockerfile) {
        var argument = StandInLines.BARE_ARG.matcher(entry.getValue());
        if (argument.matches() && view.instructions().startOf(line) == line) {
          first.putIfAbsent(argument.group(1).toLowerCase(Locale.ROOT), line);
        }
      }
    }
    return new StandInDeclarations(last, first);
  }

  /** Whether the view holds every line from the first down to {@code line}. */
  boolean holdsDownTo(int line) {
    return line <= lastUnbroken;
  }

  /** Whether a line above {@code line} declares {@code variable}, lower-cased. */
  boolean declaredAbove(String variable, int line) {
    var declared = firstDeclaration.get(variable);
    return declared != null && declared < line;
  }
}
