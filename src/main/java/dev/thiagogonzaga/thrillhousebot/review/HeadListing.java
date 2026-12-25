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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What a pull request's listing says of the content of its files, by path. The files it removes are
 * kept apart: a removed file has no content at the head, and GitHub lists it with the SHA the base
 * branch has.
 *
 * @param atHead the blob SHA of each listed file that is there at the head
 * @param removed each file the pull request removes, with the SHA of what it removes
 * @param onlyMoved the old name of each file listed as renamed with no line counted
 */
record HeadListing(Map<String, String> atHead, Map<String, String> removed, Set<String> onlyMoved) {

  HeadListing {
    atHead = Map.copyOf(atHead);
    removed = Map.copyOf(removed);
    onlyMoved = Set.copyOf(onlyMoved);
  }

  static HeadListing of(List<FileDiff> files) {
    var atHead = new HashMap<String, String>();
    var removed = new HashMap<String, String>();
    for (var file : files) {
      if (file.filename() != null && file.sha() != null) {
        ("removed".equalsIgnoreCase(file.status()) ? removed : atHead)
            .put(file.filename(), file.sha());
      }
    }
    var onlyMoved =
        files.stream()
            .filter(ReviewDiffFormatter::isPureRename)
            .map(FileDiff::previousFilename)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
    return new HeadListing(atHead, removed, onlyMoved);
  }

  /** Every SHA the listing gives, by path: what a finding raised on one of its files is about. */
  Map<String, String> listed() {
    var listed = new HashMap<>(removed);
    listed.putAll(atHead);
    return listed;
  }

  /**
   * Where the content {@code sha}, once at {@code path}, stands at the head: at {@code path} still,
   * or at another path when exactly one other holds it. A null path among several: the content is
   * there, and nothing says which of them the file became.
   */
  Optional<Standing> standing(String sha, String path) {
    if (sha.equalsIgnoreCase(atHead.get(path))) {
      return Optional.of(new Standing(path));
    }
    var others =
        atHead.entrySet().stream()
            .filter(file -> sha.equalsIgnoreCase(file.getValue()))
            .map(Map.Entry::getKey)
            .limit(2)
            .toList();
    if (!others.isEmpty()) {
      return Optional.of(new Standing(others.size() == 1 ? others.getFirst() : null));
    }
    return sha.equalsIgnoreCase(removed.get(path))
        ? Optional.of(new Standing(path))
        : Optional.empty();
  }

  /** The path a content stands at; {@code null} when it stands at several. */
  record Standing(String path) {}
}
