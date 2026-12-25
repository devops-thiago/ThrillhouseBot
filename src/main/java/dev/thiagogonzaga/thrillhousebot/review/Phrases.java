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

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Phrases of a closed list, read word by word, so a long sentence costs one look per word. A phrase
 * is written as its words, each with its alternatives: {@code "is|are ?still not shown"}. One that
 * opens with "?" may be missing, and no phrase is made of such words alone.
 *
 * @param shapes the phrases, each the alternatives of its words in order
 */
record Phrases(List<List<Slot>> shapes) {

  /** One word of a phrase: what it may be, and whether it may be missing. */
  record Slot(Set<String> words, boolean optional) {

    static Slot of(String written) {
      var optional = written.startsWith("?");
      return new Slot(Set.of(written.substring(optional ? 1 : 0).split("\\|")), optional);
    }
  }

  static Phrases of(String... shapes) {
    return new Phrases(
        Stream.of(shapes)
            .map(shape -> Stream.of(shape.split(" ")).map(Slot::of).toList())
            .toList());
  }

  /** Where the longest of the phrases starting at word {@code at} ends; -1 when none does. */
  int end(List<String> words, int at) {
    return shapes.stream().mapToInt(shape -> end(shape, words, at)).max().orElse(-1);
  }

  private static int end(List<Slot> shape, List<String> words, int at) {
    if (at < 0) {
      return -1;
    }
    var next = at;
    for (var slot : shape) {
      if (next < words.size() && slot.words().contains(words.get(next))) {
        next++;
      } else if (!slot.optional()) {
        return -1;
      }
    }
    return next;
  }
}
