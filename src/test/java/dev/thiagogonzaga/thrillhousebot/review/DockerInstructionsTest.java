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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** The escape directive of a Dockerfile, as {@link DockerInstructions} reads it (#1631). */
class DockerInstructionsTest {

  /** The instructions of {@code lines}, numbered from {@code first}, the file ending with them. */
  private static DockerInstructions parse(int first, String... lines) {
    var numbered = new TreeMap<Integer, String>();
    for (int i = 0; i < lines.length; i++) {
      numbered.put(first + i, lines[i]);
    }
    return DockerInstructions.of(numbered, true);
  }

  @Test
  void anEscapeDirectiveOnTheFirstLinesMakesABacktickContinueALine() {
    var backtick =
        parse(
            1,
            "# escape=`",
            "FROM mcr.microsoft.com/windows/servercore:ltsc2022",
            "COPY . C:\\app\\",
            "ENV A=1 `",
            "    B=2");
    var afterSyntax =
        parse(
            1,
            "# syntax=docker/dockerfile:1",
            "#  ESCAPE = `",
            "FROM mcr.microsoft.com/windows/servercore:ltsc2022",
            "ENV A=1 `",
            "    B=2");

    // A backslash ends a Windows path and continues nothing.
    assertEquals(3, backtick.end(3));
    assertEquals(4, backtick.startOf(5));
    assertEquals(4, afterSyntax.startOf(5));
  }

  @Test
  void anEscapeDirectiveAfterAnyOtherLineIsAComment() {
    for (var before : new String[] {"FROM alpine:3.20", "# a comment", "", "# unknown=1"}) {
      var dockerfile =
          parse(1, before, "# escape=`", "ENV A=1 `", "    B=2", "ENV C=3 \\", "  D=4");

      assertEquals(3, dockerfile.end(3), before);
      assertEquals(5, dockerfile.startOf(6), before);
    }
    var backslash = parse(1, "# escape=\\", "ENV A=1 `", "    B=2", "ENV C=3 \\", "  D=4");
    assertEquals(2, backslash.end(2));
    assertEquals(4, backslash.startOf(5));
  }

  @Test
  void withoutTheFirstLinesEitherMarkContinuesALine() {
    var middle = parse(10, "ENV A=1 `", "    B=2", "ENV C=3 \\", "  D=4");
    var cutAfterADirective = new TreeMap<Integer, String>();
    cutAfterADirective.put(1, "# syntax=docker/dockerfile:1");
    cutAfterADirective.put(5, "ENV A=1 `");
    cutAfterADirective.put(6, "    B=2");

    assertEquals(10, middle.startOf(11));
    assertEquals(12, middle.startOf(13));
    assertEquals(5, DockerInstructions.of(cutAfterADirective, true).startOf(6));
  }

  @Test
  void anEscapeDirectiveNamingNeitherMarkLeavesEitherToContinueALine() {
    // Docker refuses such a file; read either way, no line is cut off.
    var dockerfile = parse(1, "# escape=x", "ENV A=1 `", "    B=2", "ENV C=3 \\", "  D=4");

    assertEquals(2, dockerfile.startOf(3));
    assertEquals(4, dockerfile.startOf(5));
  }
}
