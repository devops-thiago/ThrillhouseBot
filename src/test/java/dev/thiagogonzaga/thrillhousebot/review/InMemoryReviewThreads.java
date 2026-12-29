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

import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** The review threads of one pull request, kept in memory: one for each root among its comments. */
class InMemoryReviewThreads extends ReviewThreadService {

  private final List<GitHubReviewClient.PullRequestComment> comments;

  /** The root comments of the threads the bot resolved. */
  private final Set<Long> resolved = new HashSet<>();

  /** The keys of the findings whose threads GitHub does not confirm as resolved. */
  Set<String> unconfirmed = Set.of();

  InMemoryReviewThreads(List<GitHubReviewClient.PullRequestComment> comments) {
    super(null);
    this.comments = comments;
  }

  @Override
  public Map<Long, ThreadRef> threadsByRootComment(
      String auth, String owner, String repo, int prNumber) {
    var threads = new HashMap<Long, ThreadRef>();
    for (var comment : comments) {
      if (comment.inReplyToId() == null) {
        var id = comment.id();
        threads.put(id, new ThreadRef(String.valueOf(id), resolved.contains(id)));
      }
    }
    return threads;
  }

  @Override
  public boolean resolve(String auth, String threadId) {
    var root = Long.parseLong(threadId);
    var refused =
        comments.stream()
            .filter(comment -> comment.id() == root)
            .flatMap(comment -> SuggestionFormatter.parseFindingKey(comment.body()).stream())
            .anyMatch(unconfirmed::contains);
    if (!refused) {
      resolved.add(root);
    }
    return !refused;
  }

  /** The open ones among the threads that {@code roots} started. */
  Set<Long> openAmong(List<Long> roots) {
    return roots.stream().filter(root -> !resolved.contains(root)).collect(Collectors.toSet());
  }
}
