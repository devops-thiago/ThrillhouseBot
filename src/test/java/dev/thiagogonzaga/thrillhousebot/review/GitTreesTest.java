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

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.review.GitTrees.Blob;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link GitTrees} lists what {@code git diff-tree -M} does, for each shape the rounds use. */
class GitTreesTest {

  private static final Blob ORDERS = text("orders", 0);
  private static final Blob ORDERS_EDITED = text("orders", 7);
  private static final Blob POOL = text("pool", 0);
  private static final Blob POOL_EDITED = text("pool", 3);

  @TempDir Path dir;

  private static Blob text(String name, int edited) {
    var lines = new ArrayList<String>();
    for (var i = 0; i < 20; i++) {
      lines.add("line " + i + " of the file " + name);
    }
    if (edited > 0) {
      lines.set(edited, "edited");
    }
    return new Blob(lines, false);
  }

  private record Trees(String what, Map<String, Blob> from, Map<String, Blob> to) {}

  private static final List<Trees> SHAPES =
      List.of(
          new Trees("edited", Map.of("a/O", ORDERS), Map.of("a/O", ORDERS_EDITED)),
          new Trees("moved", Map.of("a/O", ORDERS), Map.of("b/O", ORDERS)),
          new Trees("moved and edited", Map.of("a/O", ORDERS), Map.of("b/O", ORDERS_EDITED)),
          new Trees("written anew and moved", Map.of("a/O", ORDERS), Map.of("b/O", POOL)),
          new Trees(
              "trading names",
              Map.of("a/O", ORDERS, "a/P", POOL),
              Map.of("a/O", POOL, "a/P", ORDERS)),
          new Trees(
              "another left at the old name",
              Map.of("a/O", ORDERS),
              Map.of("a/O", POOL, "b/O", ORDERS)),
          new Trees(
              "a new file at the name one moved from",
              Map.of("a/O", ORDERS, "a/P", POOL),
              Map.of("b/O", ORDERS_EDITED, "a/O", POOL_EDITED)),
          new Trees(
              "two moved",
              Map.of("a/O", ORDERS, "a/P", POOL),
              Map.of("c/O", ORDERS, "c/P", POOL_EDITED)),
          new Trees(
              "one of two alike", Map.of("a/O", ORDERS), Map.of("b/X", ORDERS, "b/O", ORDERS)),
          new Trees("removed", Map.of("a/O", ORDERS, "a/P", POOL), Map.of("a/P", POOL)));

  @Test
  void theFilesListedAreGits() throws Exception {
    git("init", "-q");
    for (var shape : SHAPES) {
      assertEquals(
          asGitSays(tree(shape.from()), tree(shape.to())),
          GitTrees.differences(shape.from(), shape.to()).stream().map(GitTreesTest::line).toList(),
          shape.what());
    }
  }

  private static String line(FileDiff file) {
    return file.status().toUpperCase(java.util.Locale.ROOT).charAt(0)
        + (file.previousFilename() == null ? "" : " " + file.previousFilename())
        + " "
        + file.filename()
        + ("renamed".equals(file.status()) && file.changes() == 0 ? " as it was" : "");
  }

  /** Git's own listing in the same form, in path order. */
  private List<String> asGitSays(String from, String to) throws Exception {
    return git("diff-tree", "-r", "-M", "--name-status", from, to)
        .lines()
        .map(line -> line.split("\t"))
        .sorted((a, b) -> a[a.length - 1].compareTo(b[b.length - 1]))
        .map(
            columns ->
                (columns[0].startsWith("D") ? "R" : columns[0].substring(0, 1))
                    + " "
                    + String.join(" ", Arrays.copyOfRange(columns, 1, columns.length))
                    + ("R100".equals(columns[0]) ? " as it was" : ""))
        .toList();
  }

  private String tree(Map<String, Blob> files) throws Exception {
    git("read-tree", "--empty");
    for (var file : new TreeMap<>(files).entrySet()) {
      var path = dir.resolve(file.getKey());
      Files.createDirectories(path.getParent());
      Files.writeString(path, String.join("\n", file.getValue().lines()) + "\n");
      git("add", "--", file.getKey());
    }
    return git("write-tree").strip();
  }

  private String git(String... arguments) throws IOException, InterruptedException {
    var command =
        Stream.concat(Stream.of("git", "-c", "core.autocrlf=false"), Stream.of(arguments)).toList();
    var process =
        new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
    var output = new String(process.getInputStream().readAllBytes());
    assertEquals(0, process.waitFor(), command + ": " + output);
    return output;
  }
}
