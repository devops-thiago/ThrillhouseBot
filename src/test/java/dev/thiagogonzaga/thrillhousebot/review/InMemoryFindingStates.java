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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** The stored finding rows of one pull request, kept in memory, whose writes a test can lose. */
class InMemoryFindingStates extends FindingStates {

  final Map<String, FindingLedger.Row> rows = new LinkedHashMap<>();

  /** Whether the database refuses the next writes. */
  boolean losesWrites;

  InMemoryFindingStates(BotIdentity botIdentity) {
    super(botIdentity);
  }

  /** Whether the database refuses the next reads by the review's loader. */
  boolean losesReads;

  @Override
  public DiffLineResolver.RoundChanges roundChanges(
      ReviewOrchestrator.ReviewRequest req,
      List<String> roundHeads,
      List<GitHubPullRequestClient.FileDiff> files,
      DiffLineResolver.RoundChanges fallback) {
    refusesLoads = losesReads;
    try {
      return super.roundChanges(req, roundHeads, files, fallback);
    } finally {
      refusesLoads = false;
    }
  }

  private boolean refusesLoads;

  @Override
  public Map<String, FindingLedger.Row> load(RepoScope scope, int prNumber) {
    if (refusesLoads) {
      throw new IllegalStateException("database down");
    }
    return new LinkedHashMap<>(rows);
  }

  @Override
  public void save(
      RepoScope scope, String repository, int prNumber, Map<String, FindingLedger.Row> changed) {
    if (losesWrites) {
      throw new IllegalStateException("database down");
    }
    rows.putAll(changed);
  }

  /** The stored status of the finding under {@code key}; {@code null} when it has no row. */
  String statusOf(String key) {
    var row = rows.get(key);
    return row == null ? null : row.status().value();
  }

  /** Leaves the rows as a release that did not keep the round wrote them. */
  void forgetRounds() {
    rows.replaceAll(
        (key, row) -> row.withStatus(row.status().value(), row.status().changedHead(), null));
  }

  /** The keys of the rows stored open. */
  Set<String> openKeys() {
    var open = new TreeSet<String>();
    for (var row : rows.values()) {
      if (FindingLedger.OPEN.equals(row.status().value())) {
        open.add(row.key());
      }
    }
    return open;
  }
}
