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

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * The head-commit files one review's presence checks read (#1321), when a finding's anchor is not
 * in its file's patch: a patch carries three context lines around each change, and an anchor that
 * runs past them is still in the file.
 *
 * <p>Files are read the way {@link CitedLocationResolver} reads them ({@link
 * CitedLocationResolver#readLines}), each at most once per review and at most {@link #MAX_FILES}
 * files, counted apart from the verifier's evidence reads so neither can use up the other's. The
 * stand-in screen reads through {@link #withOwnBudget}, a view with a count of its own over the
 * same files read (#1631), so it cannot use up presence's reads either, and a file either reads is
 * fetched once. {@link DiffLineResolver} only asks for a file the pull request changes, by the path
 * GitHub lists it under, never a path a model wrote. A file past a reader's cap or unreadable
 * answers empty, and presence is then what the patch shows; a file refused for the cap is not kept
 * as unread, so the other reader can still read it.
 */
final class HeadFileLines implements DiffLineResolver.HeadFiles {

  /** Distinct files read per review for presence, and apart from them for the stand-in screen. */
  static final int MAX_FILES = 16;

  /** Where the files are read from, and what has been read, shared by every view. */
  private record Source(
      GitHubPullRequestClient prClient,
      String auth,
      String owner,
      String repo,
      String ref,
      Predicate<String> withheld,
      Map<String, Optional<List<String>>> contents) {

    /** Nothing for a file whose content is withheld (#1959): it is not read at all. */
    Optional<List<String>> read(String path) {
      return withheld.test(path)
          ? Optional.empty()
          : CitedLocationResolver.readLines(prClient, auth, owner, repo, path, ref);
    }
  }

  private final Source source;
  private final AtomicInteger reads = new AtomicInteger();

  HeadFileLines(
      GitHubPullRequestClient prClient, String auth, String owner, String repo, String ref) {
    this(prClient, auth, owner, repo, ref, path -> false);
  }

  /**
   * @param withheld the paths whose content is never sent to a model, which are answered as
   *     unreadable
   */
  HeadFileLines(
      GitHubPullRequestClient prClient,
      String auth,
      String owner,
      String repo,
      String ref,
      Predicate<String> withheld) {
    this(new Source(prClient, auth, owner, repo, ref, withheld, new ConcurrentHashMap<>()));
  }

  private HeadFileLines(Source source) {
    this.source = source;
  }

  @Override
  public Optional<List<String>> lines(String path) {
    var contents = source.contents();
    if (contents.containsKey(path)) {
      return contents.get(path);
    }
    // A refusal is answered, not stored, so the other view can still read the file.
    return reads.incrementAndGet() > MAX_FILES
        ? Optional.empty()
        : contents.computeIfAbsent(path, source::read);
  }

  /** A view of the same files read, with a count of its own. */
  @Override
  public DiffLineResolver.HeadFiles withOwnBudget() {
    return new HeadFileLines(source);
  }
}
