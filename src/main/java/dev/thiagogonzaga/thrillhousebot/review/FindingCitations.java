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

import java.util.regex.Pattern;

/**
 * Where a text cites a finding: by its file, written as the finding's path or as the end of it
 * ("waitlist.py" for {@code python/toollib/waitlist.py}), and by its line when a line or a range of
 * lines holding it follows the file ("waitlist.py:34", "sink.rs lines 27-36"). A file of the same
 * name in another folder is not the finding's file.
 */
final class FindingCitations {

  private FindingCitations() {}

  /** How closely a text cites a finding. */
  enum Cited {
    /** The text does not name the finding's file. */
    NOWHERE,
    /** The text names the finding's file, with no line or with other lines. */
    FILE,
    /** The text names the finding's file and its line, alone or inside a range. */
    LINE
  }

  /**
   * A path or a file name. Every word is read as a name once, from its start, so the text is read a
   * fixed number of times.
   */
  private static final Pattern NAME = Pattern.compile("(?<![\\w./-])[\\w.-]++(?:/[\\w.-]++)*+");

  /** The line (group 1) written after a name, with a colon or the word "line". */
  private static final Pattern LINE = Pattern.compile("(?::|\\s++lines?\\s++)(\\d{1,9})");

  /** The last line (group 1) of a range, after its first. */
  private static final Pattern RANGE_END = Pattern.compile("\\s*+[-–]\\s*+(\\d{1,9})");

  /** A sentence's full stop, or a hyphen, left at the end of a name. */
  private static final Pattern TRAILING_MARKS = Pattern.compile("[.-]++$");

  /** How closely {@code text} cites {@code finding}; {@link Cited#NOWHERE} for no text or file. */
  static Cited of(String text, Finding finding) {
    var file = finding.file();
    if (text == null || file == null || file.isBlank()) {
      return Cited.NOWHERE;
    }
    var cited = Cited.NOWHERE;
    var name = NAME.matcher(text);
    while (name.find()) {
      if (names(name.group(), file)) {
        if (holdsLine(text, name.end(), finding.line())) {
          return Cited.LINE;
        }
        cited = Cited.FILE;
      }
    }
    return cited;
  }

  /** Whether {@code name} is {@code file}, or its last folders and its name. */
  private static boolean names(String name, String file) {
    var path = TRAILING_MARKS.matcher(name).replaceFirst("");
    return !path.isEmpty() && (file.equals(path) || file.endsWith("/" + path));
  }

  /** Whether the line or the range of lines written at {@code from} holds {@code line}. */
  private static boolean holdsLine(String text, int from, int line) {
    var first = LINE.matcher(text).region(from, text.length());
    if (!first.lookingAt()) {
      return false;
    }
    var start = Integer.parseInt(first.group(1));
    var last = RANGE_END.matcher(text).region(first.end(), text.length());
    var end = last.lookingAt() ? Integer.parseInt(last.group(1)) : start;
    return start <= line && line <= end;
  }
}
