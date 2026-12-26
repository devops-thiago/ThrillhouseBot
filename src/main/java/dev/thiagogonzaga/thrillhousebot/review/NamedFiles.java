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

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * The other changed files a finding names in its title or description (#1316). A finding that says
 * a document and the code disagree sits on one of the two files and can be fixed in the other, so
 * its own file being unchanged does not show it is still open.
 */
final class NamedFiles {

  private NamedFiles() {}

  /**
   * Whether a changed file other than {@code finding}'s own, named in its title or description,
   * changed since the prior round at {@code round} (newest first), the round that raised it.
   */
  static boolean changedSince(
      int round, ReviewResponse.Finding finding, DiffLineResolver lineResolver) {
    return anyChanged(finding, lineResolver, path -> lineResolver.fileChangeSince(round, path));
  }

  /** As {@link #changedSince(int, ReviewResponse.Finding, DiffLineResolver)}, since a commit. */
  static boolean changedSince(
      String head, ReviewResponse.Finding finding, DiffLineResolver lineResolver) {
    return anyChanged(finding, lineResolver, path -> lineResolver.fileChangeSince(head, path));
  }

  private static boolean anyChanged(
      ReviewResponse.Finding finding,
      DiffLineResolver lineResolver,
      Function<String, DiffLineResolver.FileChange> change) {
    return named(text(finding), lineResolver.changedFiles()).stream()
        .filter(path -> !path.equals(finding.file()))
        .anyMatch(path -> change.apply(path) == DiffLineResolver.FileChange.CHANGED);
  }

  /**
   * The paths of {@code changedFiles} that {@code text} names: by the whole path, or by the file
   * name when no other changed file has the same name. A path with no directory counts only as a
   * file name. Prose does not keep a file's case, so names are compared ignoring case, and a path
   * or name two changed files share once case is ignored names neither. A name with no extension is
   * too common a word to read as a file.
   */
  static List<String> named(String text, Collection<String> changedFiles) {
    var named = new ArrayList<String>();
    if (text.isBlank()) {
      return named;
    }
    var lowered = lower(text);
    var paths = new HashMap<String, Integer>();
    var names = new HashMap<String, Integer>();
    for (var path : changedFiles) {
      paths.merge(lower(path), 1, Integer::sum);
      names.merge(lower(fileName(path)), 1, Integer::sum);
    }
    for (var path : changedFiles) {
      var lowerPath = lower(path);
      var name = lower(fileName(path));
      if ((path.contains("/") && paths.get(lowerPath) == 1 && mentions(lowered, lowerPath))
          || (name.contains(".") && names.get(name) == 1 && mentions(lowered, name))) {
        named.add(path);
      }
    }
    return named;
  }

  private static String lower(String s) {
    return s.toLowerCase(Locale.ROOT);
  }

  private static String text(ReviewResponse.Finding finding) {
    var title = finding.title() == null ? "" : finding.title();
    var description = finding.description() == null ? "" : finding.description();
    return title + "\n" + description;
  }

  /**
   * Whether {@code text} holds {@code name} as a name of its own: not preceded by a name character
   * (a slash may precede it, as in a longer path), and not followed by one or by a dot that runs on
   * into another name. A run of underscores right against the name is Markdown emphasis ({@code
   * _DATABASE.md_}) when the character past the run is not a name character, so it is skipped
   * before that check; {@code OLD_DATABASE.md} and {@code DATABASE.md_x} still name nothing.
   */
  private static boolean mentions(String text, String name) {
    for (var at = text.indexOf(name); at >= 0; at = text.indexOf(name, at + 1)) {
      var before = at;
      while (before > 0 && text.charAt(before - 1) == '_') {
        before--;
      }
      var after = at + name.length();
      while (after < text.length() && text.charAt(after) == '_') {
        after++;
      }
      if ((before == 0 || !isNameChar(text.charAt(before - 1)))
          && (after == text.length() || !continuesName(text, after))) {
        return true;
      }
    }
    return false;
  }

  private static boolean continuesName(String text, int at) {
    var c = text.charAt(at);
    if (c == '.') {
      return at + 1 < text.length() && Character.isLetterOrDigit(text.charAt(at + 1));
    }
    return isNameChar(c);
  }

  /** Underscores are not checked here: {@link #mentions} steps over them as emphasis first. */
  private static boolean isNameChar(char c) {
    return Character.isLetterOrDigit(c) || c == '-' || c == '.';
  }

  private static String fileName(String path) {
    return path.substring(path.lastIndexOf('/') + 1);
  }
}
