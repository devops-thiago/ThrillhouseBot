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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import java.lang.reflect.RecordComponent;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * How much of a pull request a review a limit held back keeps in memory. The description can be
 * 65,536 characters and anyone who can open a pull request writes it, so an entry must not keep it:
 * 1,000 entries of one repository would hold about 131 MB of it. The bound is on the text an entry
 * keeps, counted here over everything the entry refers to, whatever its fields are called.
 */
class HeldReviewMemoryTest {

  /** {@code DeferredReviews.MAX_HELD_CHARS}, spelled out: the bound is part of the contract. */
  private static final int MOST_TEXT_OF_AN_ENTRY = 2_048;

  /** GitHub's longest description, in a script that takes two bytes a character. */
  private static final String LONGEST_DESCRIPTION = "ç".repeat(65_536);

  private static final String SHA = "0123456789abcdef0123456789abcdef01234567";

  private final AtomicLong now = new AtomicLong(0);

  private static ReviewOrchestrator.ReviewRequest request(
      long repositoryId, int prNumber, String title, String description) {
    return ReviewOrchestrator.ReviewRequest.builder("owner", "repo", prNumber)
        .commitSha(SHA)
        .prTitle(title)
        .prDescription(description)
        .baseSha("base")
        .defaultBranch("main")
        .installationId(TestScopes.INSTALLATION_ID)
        .repositoryId(repositoryId)
        .baseRef("main")
        .build();
  }

  /** The characters of text {@code value} keeps, in itself and in every record it refers to. */
  private static long textKeptBy(Object value) throws ReflectiveOperationException {
    if (value == null || value instanceof Number || value instanceof Boolean) {
      return 0;
    }
    if (value instanceof String text) {
      return text.length();
    }
    if (!value.getClass().isRecord()) {
      return fail("an entry refers to a " + value.getClass().getName() + ", whose size is unknown");
    }
    long kept = 0;
    for (RecordComponent component : value.getClass().getRecordComponents()) {
      var accessor = component.getAccessor();
      accessor.setAccessible(true);
      kept += textKeptBy(accessor.invoke(value));
    }
    return kept;
  }

  private static long textKeptBy(DeferredReviews store) throws ReflectiveOperationException {
    long kept = 0;
    for (var entry : store.pending.values()) {
      kept += textKeptBy(entry);
    }
    return kept;
  }

  @Test
  void anEntryKeepsNoMoreTextThanItsLimitWhateverTheDescription() throws Exception {
    var store = new DeferredReviews(10, now::get);

    assertTrue(store.defer(request(1L, 1, "t".repeat(256), LONGEST_DESCRIPTION), Long.MAX_VALUE));

    var kept = textKeptBy(store);
    assertTrue(kept <= MOST_TEXT_OF_AN_ENTRY, "an entry keeps " + kept + " characters");
  }

  @Test
  void aRepositoryWithAsManyHeldReviewsAsItMayHaveKeepsNoMoreThanThatManyTimesTheLimit()
      throws Exception {
    var store =
        new DeferredReviews(
            DeferredReviews.MAX_PENDING, DeferredReviews.MAX_PENDING_PER_REPOSITORY, now::get);
    for (int pr = 1; pr <= DeferredReviews.MAX_PENDING_PER_REPOSITORY; pr++) {
      assertTrue(
          store.defer(request(1L, pr, "t".repeat(256), LONGEST_DESCRIPTION), Long.MAX_VALUE));
    }
    assertFalse(
        store.defer(
            request(1L, DeferredReviews.MAX_PENDING_PER_REPOSITORY + 1, "t", ""), Long.MAX_VALUE));

    var kept = textKeptBy(store);
    var most = (long) DeferredReviews.MAX_PENDING_PER_REPOSITORY * MOST_TEXT_OF_AN_ENTRY;
    assertTrue(kept <= most, "the repository's entries keep " + kept + " characters");
  }

  @Test
  void aRequestThatComesBackFromTheDispatcherIsKeptWithoutItsDescriptionToo() throws Exception {
    var store = new DeferredReviews(10, now::get);

    assertTrue(store.requeue(request(1L, 1, "title", LONGEST_DESCRIPTION), Long.MAX_VALUE));

    var kept = textKeptBy(store);
    assertTrue(kept <= MOST_TEXT_OF_AN_ENTRY, "an entry keeps " + kept + " characters");
  }

  @Test
  void theReviewHandedOutNamesThePullRequestAndItsHeadAndCarriesNoDescription() {
    var store = new DeferredReviews(10, now::get);
    store.defer(request(7L, 3, "title", LONGEST_DESCRIPTION), 0);

    var handedOut = store.takeDue().getFirst();

    assertEquals("owner", handedOut.owner());
    assertEquals("repo", handedOut.repo());
    assertEquals(3, handedOut.prNumber());
    assertEquals(SHA, handedOut.commitSha());
    assertEquals("title", handedOut.prTitle());
    assertEquals("main", handedOut.defaultBranch());
    assertEquals(TestScopes.INSTALLATION_ID, handedOut.installationId());
    assertEquals(7L, handedOut.repositoryId());
    assertFalse(handedOut.isManualTrigger());
    assertFalse(handedOut.forceSummary());
    // Not carried: the review reads the description, with the base, when it starts.
    assertNull(handedOut.prDescription());
  }

  @Test
  void aRequestWithExactlyAsMuchTextAsAnEntryMayKeepIsKept() throws Exception {
    var store = new DeferredReviews(10, now::get);
    var others = "owner".length() + "repo".length() + SHA.length() + "main".length();

    assertTrue(store.defer(request(1L, 1, "t".repeat(MOST_TEXT_OF_AN_ENTRY - others), ""), 0));

    assertEquals(MOST_TEXT_OF_AN_ENTRY, textKeptBy(store));
  }

  @Test
  void aRequestWithMoreTextThanAnEntryMayKeepIsRefusedAndNothingWaitsForItsPullRequest() {
    var store = new DeferredReviews(10, now::get);
    var others = "owner".length() + "repo".length() + SHA.length() + "main".length();
    assertTrue(store.defer(request(1L, 1, "title", ""), 0));

    assertFalse(store.defer(request(1L, 1, "t".repeat(MOST_TEXT_OF_AN_ENTRY - others + 1), ""), 0));

    assertTrue(store.isEmpty());
  }
}
