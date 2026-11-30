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

import java.util.regex.Matcher;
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
   * A path or a file name (group 1), and the line (group 2) or range of lines (groups 2 and 3)
   * written after it with a colon or the word "line". Every word is read as a name once, from its
   * start, so the text is read a fixed number of times.
   */
  private static final Pattern LOCATION =
      Pattern.compile(
          "(?<![\\w./-])([\\w.-]++(?:/[\\w.-]++)*+)"
              + "(?:(?::|\\s++lines?\\s++)(\\d{1,9})(?:\\s*+[-–]\\s*+(\\d{1,9}))?+)?+");

  /** A sentence's full stop, or a hyphen, left at the end of a name. */
  private static final Pattern TRAILING_MARKS = Pattern.compile("[.-]++$");

  /** How closely {@code text} cites {@code finding}; {@link Cited#NOWHERE} for no text or file. */
  static Cited of(String text, Finding finding) {
    var file = finding.file();
    if (text == null || file == null || file.isBlank()) {
      return Cited.NOWHERE;
    }
    var cited = Cited.NOWHERE;
    var location = LOCATION.matcher(text);
    while (location.find()) {
      if (names(location.group(1), file)) {
        if (holdsLine(location, finding.line())) {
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

  /** Whether the line or the range of lines {@code location} gives holds {@code line}. */
  private static boolean holdsLine(Matcher location, int line) {
    if (location.group(2) == null) {
      return false;
    }
    var from = Integer.parseInt(location.group(2));
    var to = location.group(3) == null ? from : Integer.parseInt(location.group(3));
    return from <= line && line <= to;
  }
}
