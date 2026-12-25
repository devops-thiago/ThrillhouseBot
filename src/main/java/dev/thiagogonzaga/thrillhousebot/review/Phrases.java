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
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Phrases of a closed list, read word by word in a sentence ({@link PlainWords}) with no regular
 * expression, so a long sentence costs one look per word. A phrase is written as its words, each
 * with its alternatives: {@code "is|are ?still not shown"}. One that opens with "?" may be missing,
 * and no phrase is made of such words alone.
 *
 * @param shapes the phrases, each the alternatives of its words in order
 * @param fillers the words that may stand between two words of a phrase and change nothing
 */
record Phrases(List<List<Slot>> shapes, Set<String> fillers) {

  /** One word of a phrase: what it may be, and whether it may be missing. */
  record Slot(Set<String> words, boolean optional) {

    static Slot of(String written) {
      var optional = written.startsWith("?");
      var words = Stream.of(written.substring(optional ? 1 : 0).split("\\|"));
      // A list joined from two may hold a word twice.
      return new Slot(words.collect(Collectors.toUnmodifiableSet()), optional);
    }
  }

  static Phrases of(Set<String> fillers, String... shapes) {
    return new Phrases(
        Stream.of(shapes).map(shape -> Stream.of(shape.split(" ")).map(Slot::of).toList()).toList(),
        fillers);
  }

  /** Where the longest of the phrases starting at word {@code at} ends; -1 when none does. */
  int end(PlainWords words, int at) {
    var end = -1;
    for (var shape : shapes) {
      end = Math.max(end, end(shape, words, at));
    }
    return end;
  }

  private int end(List<Slot> shape, PlainWords words, int at) {
    var next = at;
    for (var slot : shape) {
      var from = next == at ? at : withoutFillers(words, next);
      if (from < words.size() && slot.words().contains(words.word(from))) {
        next = from + 1;
      } else if (!slot.optional()) {
        return -1;
      }
    }
    return next;
  }

  private int withoutFillers(PlainWords words, int from) {
    var next = from;
    while (next < words.size() && fillers.contains(words.word(next))) {
      next++;
    }
    return next;
  }
}
