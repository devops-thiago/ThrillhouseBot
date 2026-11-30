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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * {@link InventedArtifacts} reads each artifact's clause on from the last break that settles one,
 * where it used to read the sentence from its start for every artifact. {@link
 * InventedArtifactsBefore} is the class as it was; the two must judge every sentence alike.
 */
class InventedArtifactsClauseReadingTest {

  private static final Path SOURCES = Path.of("src/main/java/dev/thiagogonzaga/thrillhousebot");

  private static final Path TESTS = Path.of("src/test/java/dev/thiagogonzaga/thrillhousebot");

  private static final Pattern LITERAL = Pattern.compile("\"((?:[^\"\\\\\n]|\\\\.)*+)\"");

  private static final Pattern LOWER_WORD = Pattern.compile("[a-z]{2,}+");

  /** What stands between words: every break the class reads, and what it reads as no break. */
  private static final List<String> BETWEEN =
      List.of(
          " ",
          " ",
          " ",
          " ",
          " ",
          " ",
          ", ",
          ", ",
          ", ",
          "; ",
          ": ",
          ". ",
          "! ",
          "? ",
          " — ",
          " – ",
          ",",
          " - ",
          "-",
          "_",
          " e.g. ",
          ", e.g. ",
          ", i.e. ",
          ", including ",
          " such as ",
          ", however, ",
          " — in fact — ",
          ", in v2.0, ",
          " (",
          ") ",
          "/",
          ".",
          " Dr. ",
          " etc. ",
          " 1,000 ",
          " 10:30 ",
          " v1.2 ",
          "n't ",
          " `",
          "` ",
          " **",
          "** ",
          " _",
          "_ ",
          "\n",
          "  ");

  /** The words that decide most readings, drawn more often than the rest of the vocabulary. */
  private static final List<String> FREQUENT =
      List.of(
          "a",
          "a",
          "a",
          "an",
          "new",
          "the",
          "page",
          "page",
          "screen",
          "migration",
          "endpoint",
          "pages",
          "settings",
          "admin",
          "billing",
          "it",
          "is",
          "gets",
          "was",
          "not",
          "never",
          "without",
          "nor",
          "no",
          "longer",
          "and",
          "or",
          "then",
          "but",
          "adds",
          "add",
          "added",
          "removes",
          "remove",
          "removed",
          "drops",
          "replaces",
          "renames",
          "with",
          "to",
          "into",
          "by",
          "will",
          "does",
          "ships",
          "ship",
          "builds",
          "build",
          "old",
          "SettingsPage",
          "a settings page",
          "a settings page",
          "an admin screen",
          "a new billing endpoint",
          "a users migration",
          "a cache page",
          "an audit endpoint",
          "new report screens");

  private static List<String> vocabulary() throws IOException {
    var words = new TreeSet<String>();
    var source = Files.readString(SOURCES.resolve("review/InventedArtifacts.java"));
    var literal = LITERAL.matcher(source);
    while (literal.find()) {
      var word = LOWER_WORD.matcher(literal.group(1));
      while (word.find()) {
        words.add(word.group());
      }
    }
    return List.copyOf(words);
  }

  /** Every string the class's own tests hold, each read as a sentence. */
  private static List<String> testInputs() throws IOException {
    var inputs = new ArrayList<String>();
    var literal =
        LITERAL.matcher(Files.readString(TESTS.resolve("review/InventedArtifactsTest.java")));
    while (literal.find()) {
      inputs.add(literal.group(1).replace("\\\"", "\"").replace("\\n", "\n"));
    }
    return inputs;
  }

  private static String sentence(Random random, List<String> vocabulary, int words) {
    var text = new StringBuilder();
    for (int i = 0; i < words; i++) {
      var frequent = random.nextInt(10) < 6;
      var pool = frequent ? FREQUENT : vocabulary;
      text.append(pool.get(random.nextInt(pool.size())));
      text.append(BETWEEN.get(random.nextInt(BETWEEN.size())));
    }
    return text.toString();
  }

  private static final List<List<List<String>>> PATHS =
      List.of(
          List.of(),
          List.of(List.of("web", "settings", "page", "tsx")),
          List.of(List.of("db", "migration", "sql"), List.of("api", "admin", "endpoint", "go")));

  @Test
  void everySentenceIsJudgedAsItWasBefore() throws IOException {
    var vocabulary = vocabulary();
    assertTrue(vocabulary.containsAll(List.of("removes", "without", "page", "including")));
    var random = new Random(20261130L);
    var sentences = new ArrayList<>(testInputs());
    assertTrue(sentences.size() > 100, "" + sentences.size());
    for (int i = 0; i < 220_000; i++) {
      sentences.add(sentence(random, vocabulary, 1 + random.nextInt(i % 50 == 0 ? 120 : 28)));
    }
    var invented = 0;
    var differing = new ArrayList<String>();
    for (int i = 0; i < sentences.size(); i++) {
      var sentence = sentences.get(i);
      var paths = PATHS.get(i % PATHS.size());
      var lines = i % 2 == 0 ? List.<List<String>>of() : List.of(List.of("settings", "screen"));
      var now =
          InventedArtifacts.invents(
              sentence, new InventedArtifacts.Change(paths, lines, i % 3 != 0));
      var before =
          InventedArtifactsBefore.invents(
              sentence, new InventedArtifactsBefore.Change(paths, lines, i % 3 != 0));
      invented += now ? 1 : 0;
      if (now != before && differing.size() < 5) {
        differing.add(sentence);
      }
    }

    assertEquals(List.of(), differing);
    // The sentences reach both answers, so agreement says something.
    assertTrue(invented > 20_000 && invented < sentences.size() - 20_000, "" + invented);
  }

  @Test
  void aTextOfManySentencesIsScreenedAsItWasBefore() throws IOException {
    var vocabulary = vocabulary();
    var random = new Random(7L);
    for (int i = 0; i < 5_000; i++) {
      var text = new StringBuilder();
      for (int s = 0; s < 4; s++) {
        text.append(sentence(random, vocabulary, 1 + random.nextInt(20))).append(". ");
      }
      var paths = PATHS.get(i % PATHS.size());
      assertEquals(
          InventedArtifactsBefore.withoutInvented(
              text.toString(), new InventedArtifactsBefore.Change(paths, List.of(), true)),
          InventedArtifacts.withoutInvented(
              text.toString(), new InventedArtifacts.Change(paths, List.of(), true)));
    }
  }
}
