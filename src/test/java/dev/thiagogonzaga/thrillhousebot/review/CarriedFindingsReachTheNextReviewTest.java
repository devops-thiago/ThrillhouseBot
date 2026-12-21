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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The findings a superseded run verified reach the next review of the pull request, whatever became
 * of the run that was queued for the head that superseded it. That run can end before it starts
 * (replaced while it waited for a repository slot, held back by a limit, skipped by a filter) or
 * after it took the findings (a failure, a label gate), and the review that comes next is then of
 * another head, or of the same head again.
 */
class CarriedFindingsReachTheNextReviewTest {

  private static final String REVIEWED = "23e2771aaaa";
  private static final String SUPERSEDING = "c957198bbbb";
  private static final String NEWER = "69d7bd6cccc";

  private static final RepoScope SCOPE =
      new RepoScope(TestScopes.INSTALLATION_ID, TestScopes.REPOSITORY_ID);

  private final SupersededFindingsCarryover carryover = new SupersededFindingsCarryover();

  private static ReviewResponse.Finding finding(String title) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("high")
        .file("src/Main.java")
        .line(10)
        .title(title)
        .description("d")
        .suggestionOld("guard(x)")
        .suggestionNew("guard(x, y)")
        .build();
  }

  private List<ReviewResponse.Finding> takenFor(String head) {
    return carryover.take(SCOPE, "owner", "repo", 18, head).verified().stream()
        .map(SupersededFindingsCarryover.Verified::finding)
        .toList();
  }

  @Test
  void aReviewOfANewerHeadGetsThemWhenTheRunForTheSupersedingHeadNeverStarted() {
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 18, REVIEWED, SUPERSEDING),
        List.of(finding("Lost")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    assertEquals(List.of(finding("Lost")), takenFor(NEWER));
  }

  @Test
  void aReviewWhoseHeadIsNotKnownGetsThem() {
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 18, REVIEWED, SUPERSEDING),
        List.of(finding("Lost")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    assertEquals(List.of(finding("Lost")), takenFor(null));
  }

  @Test
  void aReviewOfTheSupersededHeadItselfGetsThemWhenTheBranchWentBackToIt() {
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 18, REVIEWED, SUPERSEDING),
        List.of(finding("Lost")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    assertEquals(List.of(finding("Lost")), takenFor(REVIEWED));
  }

  @Test
  void aRunThatTookThemAndEndedWithoutPostingLeavesThemForTheNextRun() {
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 18, REVIEWED, SUPERSEDING),
        List.of(finding("Lost")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    takenFor(SUPERSEDING);

    assertEquals(List.of(finding("Lost")), takenFor(SUPERSEDING));
    assertEquals(List.of(finding("Lost")), takenFor(NEWER));
  }

  @Test
  void aRunThatTookThemAndStoodDownHandsOnWhatItVerifiedOnce() {
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 18, REVIEWED, SUPERSEDING),
        List.of(finding("Lost")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);
    takenFor(SUPERSEDING);

    // Its findings hold the carried one it kept beside its own; one copy of each goes on.
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 18, SUPERSEDING, NEWER),
        List.of(finding("Lost"), finding("Own")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    assertEquals(List.of(finding("Lost"), finding("Own")), takenFor(NEWER));
  }

  @Test
  void aRunThatTookThemKeptNoneAndStoodDownHandsOnNothing() {
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 18, REVIEWED, SUPERSEDING),
        List.of(finding("Lost")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);
    takenFor(SUPERSEDING);

    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 18, SUPERSEDING, NEWER),
        List.of(),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    assertTrue(takenFor(NEWER).isEmpty());
  }
}
