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

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * What GitHub lists between two trees, by git's rename rules: only a file that is gone pairs with
 * one that is new, an equal blob first, then the most alike of those at least half alike, and what
 * pairs with none is listed as removed or added. {@code GitTreesTest} holds it to git itself.
 */
final class GitTrees {

  private GitTrees() {}

  /**
   * A file's content.
   *
   * @param binary whether GitHub takes it for binary and counts no line of it
   */
  record Blob(List<String> lines, boolean binary) {

    /** The same for the same content, and for no other. */
    String sha() {
      return UUID.nameUUIDFromBytes(String.join("\n", lines).getBytes(StandardCharsets.UTF_8))
          .toString();
    }

    private int size() {
      return lines.stream().mapToInt(line -> line.length() + 1).sum();
    }

    private Map<String, Integer> counts() {
      var counts = new HashMap<String, Integer>();
      lines.forEach(line -> counts.merge(line, 1, Integer::sum));
      return counts;
    }

    /** The lines of this content that {@code other} does not hold. */
    private List<String> without(Blob other) {
      var held = other.counts();
      return lines.stream().filter(line -> held.merge(line, -1, Integer::sum) < 0).toList();
    }

    /** How much of the larger of the two is in both, in percent of its size. */
    int likeness(Blob other) {
      var alone = without(other).stream().mapToInt(line -> line.length() + 1).sum();
      return (size() - alone) * 100 / Math.max(1, Math.max(size(), other.size()));
    }
  }

  private record Pair(String before, String now, int likeness) {}

  /**
   * The files that differ between {@code from} and {@code to}, each tree by path, in path order.
   */
  static List<FileDiff> differences(Map<String, Blob> from, Map<String, Blob> to) {
    var renamed = renames(from, to);
    var files = new TreeMap<String, FileDiff>();
    to.forEach(
        (path, blob) -> {
          var before = renamed.getOrDefault(path, from.containsKey(path) ? path : null);
          if (before == null) {
            files.put(path, listed(path, "added", null, blob, new Blob(List.of(), blob.binary())));
          } else if (!before.equals(path)) {
            files.put(path, listed(path, "renamed", before, blob, from.get(before)));
          } else if (!from.get(path).sha().equals(blob.sha())) {
            files.put(path, listed(path, "modified", null, blob, from.get(path)));
          }
        });
    from.forEach(
        (path, blob) -> {
          if (!to.containsKey(path) && !renamed.containsValue(path)) {
            // GitHub gives a removed file the SHA it had: there is no other.
            files.put(
                path,
                listed(path, "removed", null, new Blob(List.of(), blob.binary()), blob).toBuilder()
                    .sha(blob.sha())
                    .build());
          }
        });
    return new ArrayList<>(files.values());
  }

  private static FileDiff listed(String path, String status, String before, Blob now, Blob then) {
    var counted = !now.binary() && !then.binary();
    var additions = counted ? now.without(then).size() : 0;
    var deletions = counted ? then.without(now).size() : 0;
    return FileDiff.builder(path)
        .status(status)
        .previousFilename(before)
        .additions(additions)
        .deletions(deletions)
        .changes(additions + deletions)
        .sha(now.sha())
        .build();
  }

  /** Each new path that was renamed, with the path it had. */
  private static Map<String, String> renames(Map<String, Blob> from, Map<String, Blob> to) {
    var gone = new TreeSet<>(from.keySet());
    gone.removeAll(to.keySet());
    var fresh = new TreeSet<>(to.keySet());
    fresh.removeAll(from.keySet());
    var pairs = new ArrayList<Pair>();
    for (var before : gone) {
      for (var now : fresh) {
        var likeness =
            from.get(before).sha().equals(to.get(now).sha())
                ? 101
                : from.get(before).likeness(to.get(now));
        if (likeness >= 50) {
          pairs.add(new Pair(before, now, likeness));
        }
      }
    }
    pairs.sort(
        Comparator.comparingInt(Pair::likeness)
            .reversed()
            .thenComparing(pair -> !fileName(pair.before()).equals(fileName(pair.now()))));
    var renamed = new HashMap<String, String>();
    for (var pair : pairs) {
      if (!renamed.containsKey(pair.now()) && !renamed.containsValue(pair.before())) {
        renamed.put(pair.now(), pair.before());
      }
    }
    return renamed;
  }

  private static String fileName(String path) {
    return path.substring(path.lastIndexOf('/') + 1);
  }
}
