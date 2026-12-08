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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The Java sources under {@code src/main/java} as {@link BotNameSpellingTest} reads them. A file
 * gives its string literals, text blocks and character literals, each with where it stands, and its
 * code: the text with every comment blanked and every literal blanked between its quotes. A blank
 * keeps its line break, so an offset in the code is the same offset in the text, and a literal
 * still shows in the code as its two quotes.
 */
final class MainSources {

  private static final Path ROOT = Path.of("src", "main", "java");

  /** Where the {@linkplain Source#file() name} of a file starts. */
  private static final Path PACKAGE_ROOT =
      ROOT.resolve(Path.of("dev", "thiagogonzaga", "thrillhousebot"));

  private MainSources() {}

  /** A source file: its path under the package root, its text, its code and its literals. */
  record Source(String file, String text, String code, List<Literal> literals) {}

  /**
   * A literal: where it starts and ends in its file, quotes included, the line it starts on, its
   * opening quote, whether it is a text block, and what stands between its quotes as written.
   */
  record Literal(
      String file, int start, int end, int line, char quote, boolean textBlock, String text) {

    /** Where {@link #text()} starts in the file. */
    int textStart() {
      return start + (textBlock ? 3 : 1);
    }
  }

  /** Every Java file under {@code src/main/java}, in path order. */
  static List<Source> all() throws IOException {
    try (var files = Files.walk(ROOT)) {
      return files
          .filter(file -> file.toString().endsWith(".java"))
          .sorted()
          .map(file -> of(nameOf(file), read(file)))
          .toList();
    }
  }

  /** {@code text} read as the source of {@code file}. */
  static Source of(String file, String text) {
    var code = new StringBuilder(text);
    var literals = new ArrayList<Literal>();
    var line = 1;
    var at = 0;
    while (at < text.length()) {
      var end = endOfToken(text, at);
      var first = text.charAt(at);
      if (first == '"' || first == '\'') {
        literals.add(literal(file, text, at, end, line));
        blank(code, at + 1, end - 1);
      } else if (end > at + 1) {
        blank(code, at, end);
      }
      line += newlines(text, at, end);
      at = end;
    }
    return new Source(file, text, code.toString(), List.copyOf(literals));
  }

  private static Literal literal(String file, String text, int start, int end, int line) {
    var textBlock = text.startsWith("\"\"\"", start);
    var quotes = textBlock ? 3 : 1;
    var content = text.substring(start + quotes, Math.max(start + quotes, end - quotes));
    return new Literal(file, start, end, line, text.charAt(start), textBlock, content);
  }

  private static void blank(StringBuilder code, int from, int to) {
    for (var index = from; index < to; index++) {
      var character = code.charAt(index);
      if (character != '\n' && character != '\r') {
        code.setCharAt(index, ' ');
      }
    }
  }

  private static int newlines(String text, int from, int to) {
    var count = 0;
    for (var index = from; index < to; index++) {
      if (text.charAt(index) == '\n') {
        count++;
      }
    }
    return count;
  }

  /** The offset just past the comment, literal or single character of code at {@code at}. */
  private static int endOfToken(String text, int at) {
    if (text.startsWith("//", at) || text.startsWith("/*", at)) {
      return endOfComment(text, at);
    }
    var character = text.charAt(at);
    return character == '"' || character == '\'' ? endOfLiteral(text, at) : at + 1;
  }

  private static int endOfComment(String text, int start) {
    if (text.startsWith("//", start)) {
      var end = text.indexOf('\n', start);
      return end < 0 ? text.length() : end;
    }
    var end = text.indexOf("*/", start + 2);
    return end < 0 ? text.length() : end + 2;
  }

  /** The offset just past the string, text block or character literal starting at {@code start}. */
  private static int endOfLiteral(String text, int start) {
    var quote = text.charAt(start);
    var textBlock = text.startsWith("\"\"\"", start);
    var index = start + (textBlock ? 3 : 1);
    while (index < text.length()) {
      var character = text.charAt(index);
      if (character == '\\') {
        index += 2;
        continue;
      }
      if (textBlock && text.startsWith("\"\"\"", index)) {
        return index + 3;
      }
      if (!textBlock && character == quote) {
        return index + 1;
      }
      index++;
    }
    return text.length();
  }

  private static String nameOf(Path file) {
    return PACKAGE_ROOT
        .relativize(file)
        .toString()
        .replace(file.getFileSystem().getSeparator(), "/");
  }

  private static String read(Path file) {
    try {
      return Files.readString(file);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
