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

import java.util.BitSet;
import java.util.List;

/**
 * Tells the lines of a comment the bot posted that sit in a fenced code block from the rest.
 *
 * <p>Code is the one place where text the bot did not write is posted as it came: a line of a
 * fenced block can be any text, a hidden marker of the bot's own included. So a reader that looks
 * for a marker on a line of its own asks here first, and takes the marker only outside a block.
 *
 * <p>This does not work out how GitHub nests blocks. It reads the one form the bot writes a block
 * in ({@link MarkdownSafe#fenceFor}): an opening line of three or more backticks and at most a
 * language tag, then the content, which holds no run of backticks as long, then the same run on a
 * line of its own. Indentation before a fence line is ignored, because a block under a list item is
 * posted indented. Comments posted by earlier versions carry model text as it was written, tilde
 * fences among it, and a tilde fence is read the same way.
 *
 * <p>Where the two readings could differ, a line counts as code. A marker the bot wrote is then not
 * found, and its reader does what it does for a comment without one; a line of quoted text is never
 * taken for a marker.
 */
final class PostedFences {

  private static final int SHORTEST_FENCE = 3;

  private PostedFences() {}

  /**
   * The lines of {@code lines} that open, close or sit in a fenced block. A block left open runs to
   * the last line.
   */
  static BitSet inCode(List<String> lines) {
    var code = new BitSet(lines.size());
    char marker = 0;
    int length = 0;
    for (int i = 0; i < lines.size(); i++) {
      var line = lines.get(i).strip();
      if (marker == 0) {
        length = opens(line);
        marker = length == 0 ? 0 : line.charAt(0);
      } else if (run(line, marker) >= length && run(line, marker) == line.length()) {
        code.set(i);
        marker = 0;
      }
      code.set(i, code.get(i) || marker != 0);
    }
    return code;
  }

  /**
   * The length of the fence a stripped line opens, or 0 when it opens none: a run of at least three
   * backticks with no backtick after it, or of at least three tildes.
   */
  private static int opens(String line) {
    int backticks = run(line, '`');
    if (backticks >= SHORTEST_FENCE) {
      return line.indexOf('`', backticks) < 0 ? backticks : 0;
    }
    int tildes = run(line, '~');
    return tildes >= SHORTEST_FENCE ? tildes : 0;
  }

  /** How many times {@code marker} repeats at the start of {@code line}. */
  private static int run(String line, char marker) {
    int end = 0;
    while (end < line.length() && line.charAt(end) == marker) {
      end++;
    }
    return end;
  }
}
