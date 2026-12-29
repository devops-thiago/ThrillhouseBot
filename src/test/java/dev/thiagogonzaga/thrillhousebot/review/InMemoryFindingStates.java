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
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import java.util.LinkedHashMap;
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

  @Override
  public Map<String, FindingLedger.Row> load(RepoScope scope, int prNumber) {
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
        (key, row) -> {
          var status = row.status();
          // That release left the head of the last change on an open row too.
          var changed =
              status.changedHead() == null && FindingLedger.OPEN.equals(status.value())
                  ? status.raisedHead()
                  : status.changedHead();
          return row.withStatus(status.value(), changed, null);
        });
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
