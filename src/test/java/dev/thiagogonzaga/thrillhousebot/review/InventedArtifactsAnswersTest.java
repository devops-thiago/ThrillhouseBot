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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Holds {@link InventedArtifacts} to recorded answers. {@code invented-artifacts-answers.tsv} holds
 * what the class answered when every artifact's clause was read from the start of its sentence,
 * before the clauses were read on from the last settled break; the two readings were compared over
 * generated sentences with no difference, and lines added since were taken from the class as it
 * stood then. Each line is a set of words the change backs (or {@code -}), whether the sentence
 * invents an artifact under it, the sentence, and what is left of it as a text ({@code =} for all
 * of it). A sentence stands under several sets, so that an artifact after the first is judged too:
 * the answer stops at the first artifact nothing backs.
 *
 * <p>A line is changed only with the rule it records; a new reading of clauses adds lines.
 */
class InventedArtifactsAnswersTest {

  private static final String ANSWERS = "invented-artifacts-answers.tsv";

  private record Answer(List<String> backed, boolean invents, String sentence, String kept) {}

  private static String unescaped(String field) {
    var text = new StringBuilder(field.length());
    for (int i = 0; i < field.length(); i++) {
      char c = field.charAt(i);
      if (c != '\\') {
        text.append(c);
        continue;
      }
      i++;
      char escaped = field.charAt(i);
      text.append(
          switch (escaped) {
            case 'n' -> '\n';
            case 't' -> '\t';
            case 'r' -> '\r';
            default -> escaped;
          });
    }
    return text.toString();
  }

  private static List<Answer> answers() throws IOException {
    var answers = new ArrayList<Answer>();
    try (var in = InventedArtifactsAnswersTest.class.getResourceAsStream(ANSWERS)) {
      for (var line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
        var fields = line.split("\t", -1);
        var sentence = unescaped(fields[2]);
        answers.add(
            new Answer(
                fields[0].equals("-") ? List.of() : List.of(fields[0].split(",")),
                fields[1].equals("1"),
                sentence,
                fields[3].equals("=") ? sentence : unescaped(fields[3])));
      }
    }
    return answers;
  }

  private static InventedArtifacts.Change backing(List<String> words) {
    var each = words.stream().map(List::of).toList();
    return new InventedArtifacts.Change(each, each, true);
  }

  @Test
  void everyRecordedSentenceIsJudgedAndScreenedAsRecorded() throws IOException {
    var answers = answers();
    assertTrue(answers.size() > 5_000, "" + answers.size());
    var wrong = new ArrayList<String>();
    var inventing = 0;
    for (var answer : answers) {
      var change = backing(answer.backed());
      inventing += answer.invents() ? 1 : 0;
      if (InventedArtifacts.invents(answer.sentence(), change) != answer.invents()
          || !InventedArtifacts.withoutInvented(answer.sentence(), change).equals(answer.kept())) {
        wrong.add(answer.backed() + " " + answer.sentence());
      }
    }

    assertEquals(List.of(), wrong.stream().limit(5).toList(), wrong.size() + " lines differ");
    assertTrue(inventing > 1_000 && inventing < answers.size() - 1_000, "" + inventing);
  }

  /**
   * A ceiling, not a measurement. A sentence of many clauses, each opening a clause of its own, is
   * read in a fraction of a second when every clause settles where the next one is read from: the
   * work grows with the sentence. Read from the start of the sentence for each artifact, the work
   * grows with its square and takes minutes at this size. The bound is about a hundred times what
   * the reading needs, and without settling the reading takes between 7 and 25 times the bound,
   * depending on the clause, so it fails only when breaks stop settling, whatever machine runs it.
   */
  @Test
  void aSentenceOfManyClausesIsReadOnFromEachSettledBreak() {
    var backed = backing(List.of("settings"));
    for (var clause :
        List.of(
            "it removes cruft and adds a settings page, ",
            "it never drops a settings page, ",
            "removes cruft and adds a settings page, ",
            "that is a settings page; ")) {
      var sentence = "The change: " + clause.repeat(16_000) + "and it adds a bar page.";

      assertTrue(
          assertTimeoutPreemptively(
              Duration.ofSeconds(30), () -> InventedArtifacts.invents(sentence, backed)),
          clause);
    }
    assertFalse(
        InventedArtifacts.invents(
            "The change: " + "it removes cruft and adds a settings page, ".repeat(16_000), backed));
  }
}
