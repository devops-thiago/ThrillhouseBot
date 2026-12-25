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

/**
 * The head-commit files one review's presence checks read (#1321), when a finding's anchor is not
 * in its file's patch: a patch carries three context lines around each change, and an anchor that
 * runs past them is still in the file.
 *
 * <p>Files are read the way {@link CitedLocationResolver} reads them ({@link
 * CitedLocationResolver#readText}; an empty file answers no line, which is not a file that could
 * not be read), each at most once per review and at most {@link #MAX_FILES} files, counted apart
 * from the verifier's evidence reads so neither can use up the other's. The stand-in screen reads
 * through {@link #withOwnBudget}, a view with a count of its own over the same files read (#1631),
 * so it cannot use up presence's reads either, and a file either reads is fetched once. {@link
 * DiffLineResolver} only asks for a file GitHub lists, by the path it lists it under: one the pull
 * request changes, or the name a comparison of two of its heads gives a file that moved out of it.
 * It never asks for a path a model wrote. A file past a reader's cap or unreadable answers empty,
 * and presence is then what the patch shows, or unknown for a file GitHub lists without a patch; a
 * file refused for the cap is not kept as unread, so the other reader can still read it.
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
      Map<String, Optional<List<String>>> contents) {

    Optional<List<String>> read(String path) {
      return CitedLocationResolver.readText(prClient, auth, owner, repo, path, ref)
          .map(CitedLocationResolver::splitLines);
    }
  }

  private final Source source;
  private final AtomicInteger reads = new AtomicInteger();

  HeadFileLines(
      GitHubPullRequestClient prClient, String auth, String owner, String repo, String ref) {
    this(new Source(prClient, auth, owner, repo, ref, new ConcurrentHashMap<>()));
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
