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

import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.FileChange;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.Whereabouts;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Which files changed since each earlier round, and where each is now, read from the stored finding
 * rows first (#1319): a row keeps its file's blob SHA at the head of the round that raised it, and
 * the pull request's listing gives the blob SHAs at this head. The same SHA is the same content, at
 * its old name or at the one other name that holds it, without a call to GitHub and after a
 * force-push too. Where the SHA stands nowhere, or no row knows the file at that round, the
 * comparison of the two heads tells ({@code comparison}, {@link RoundFileChanges}).
 *
 * <p>The rows also say how each finding was anchored in the round that raised it ({@link
 * #raisedAnchor}), whatever the rounds' heads are.
 */
final class StoredRoundChanges implements DiffLineResolver.RoundChanges {

  private final Map<String, String> blobsAtRaise = new HashMap<>();
  private final Map<String, DiffLineResolver.RaisedAnchor> anchors = new HashMap<>();
  private final List<String> roundHeads;
  private final HeadListing headListing;
  private final DiffLineResolver.RoundChanges comparison;

  /**
   * @param rows the pull request's stored rows
   * @param roundHeads each prior round's head, newest first; empty when the rounds' heads cannot be
   *     told apart from their responses
   * @param headListing what the pull request's listing says of this head's files
   * @param comparison what answers where the rows do not
   */
  StoredRoundChanges(
      Iterable<FindingLedger.Row> rows,
      List<String> roundHeads,
      HeadListing headListing,
      DiffLineResolver.RoundChanges comparison) {
    // A round with no recorded head holds a null here, so no List.copyOf.
    this.roundHeads = new ArrayList<>(roundHeads);
    this.headListing = headListing;
    this.comparison = comparison;
    for (var row : rows) {
      var raisedHead = row.status().raisedHead();
      var file = row.subject().file();
      if (raisedHead != null && file != null && row.blobSha() != null) {
        blobsAtRaise.put(at(raisedHead, file), row.blobSha());
      }
      if (row.anchor() != null) {
        anchors.put(row.key(), row.anchor());
      }
    }
  }

  @Override
  public FileChange since(int round, String path) {
    return whereabouts(round, path).change();
  }

  @Override
  public Whereabouts whereabouts(int round, String path) {
    var head = round >= 0 && round < roundHeads.size() ? roundHeads.get(round) : null;
    var then = head == null || path == null ? null : blobsAtRaise.get(at(head, path));
    if (then == null) {
      var compared = comparison.whereabouts(round, path);
      // Where nothing says what became of it, the pull request does, and shows no edit.
      return path != null && compared.path() == null && headListing.onlyMoved().contains(path)
          ? new Whereabouts(FileChange.UNCHANGED, null, null, true)
          : compared;
    }
    return headListing
        .standing(then, path)
        .map(standing -> new Whereabouts(FileChange.UNCHANGED, standing.path(), then, true))
        .orElseGet(() -> asCompared(then, path, comparison.whereabouts(round, path)));
  }

  /**
   * {@code compared} for the file at {@code path} whose content then, {@code then}, no file of this
   * head's listing holds. Under its own name the listing shows it changed when it lists that at
   * all. Renamed with no line counted, it changed unless the comparison gives the same SHA.
   */
  private Whereabouts asCompared(String then, String path, Whereabouts compared) {
    var moved = compared.path() != null && !compared.path().equals(path);
    var changed =
        moved
            ? compared.blobSha() != null && !then.equalsIgnoreCase(compared.blobSha())
            : headListing.atHead().containsKey(path);
    return changed
        ? new Whereabouts(
            FileChange.CHANGED, compared.path(), compared.blobSha(), compared.linesCounted())
        : compared;
  }

  /**
   * No line of a file the blobs show unchanged where it was is added since the round. For any other
   * the blobs cannot say which lines changed, so the answer is the comparison's.
   */
  @Override
  public Optional<Set<Integer>> addedLinesSince(int round, String path) {
    var now = whereabouts(round, path);
    return now.change() == FileChange.UNCHANGED && now.path() != null && now.path().equals(path)
        ? Optional.of(Set.of())
        : comparison.addedLinesSince(round, path);
  }

  @Override
  public Optional<DiffLineResolver.RaisedAnchor> raisedAnchor(String key) {
    return Optional.ofNullable(anchors.get(key));
  }

  private static String at(String head, String path) {
    return head.toLowerCase(Locale.ROOT) + '\0' + path;
  }
}
