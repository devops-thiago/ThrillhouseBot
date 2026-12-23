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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse;
import jakarta.ws.rs.WebApplicationException;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.OngoingStubbing;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

class ReviewListingTest {

  private static final String ACCEPT = "application/vnd.github+json";
  private static final String BOT = "thrillhousebot[bot]";
  private static final String OTHER_BOT = "thrillhouse-bot[bot]";

  private final GitHubReviewClient reviewClient = mock(GitHubReviewClient.class);
  private final GitHubGraphQLClient graphQLClient = mock(GitHubGraphQLClient.class);
  private final ReviewListing listing =
      new ReviewListing(reviewClient, graphQLClient, BotIdentity.of(BOT, OTHER_BOT));

  /** As many reviews by someone else as the listing returns at most, ids from 1,000 up. */
  private List<ReviewResponse> fullListing() {
    var reviews =
        new ArrayList<>(
            LongStream.range(0, ReviewListing.MAX_LISTED_REVIEWS)
                .mapToObj(
                    i ->
                        ReviewResponse.builder(1_000 + i)
                            .body("")
                            .state("COMMENTED")
                            .commitId("sha9")
                            .user(new ReviewResponse.User("someone"))
                            .build())
                .toList());
    when(reviewClient.listReviews("auth", ACCEPT, "o", "r", 1)).thenReturn(reviews);
    return reviews;
  }

  private void approvalsBy(String login, String nodes) throws JacksonException {
    ownReviewsBy(login, nodes, "");
  }

  private void ownReviewsBy(String login, String approved, String dismissed)
      throws JacksonException {
    ownReviewsBy(login, approved, dismissed, "");
  }

  private static JsonNode json(String text) throws JacksonException {
    return TestMappers.strict().readTree(text);
  }

  @Test
  void listingBelowTheLimitIsReturnedAsReadWithoutASecondCall() {
    var reviews =
        List.of(
            ReviewResponse.builder(1L)
                .body("")
                .state("APPROVED")
                .commitId("sha1")
                .user(new ReviewResponse.User(BOT))
                .build());
    when(reviewClient.listReviews("auth", ACCEPT, "o", "r", 1)).thenReturn(reviews);

    assertSame(reviews, listing.list("auth", "o", "r", 1));
    verifyNoInteractions(graphQLClient);
  }

  @Test
  void approvalTheBotGaveBeforeTheListedReviewsIsPutInFrontOfThem() throws Exception {
    var listed = fullListing();
    approvalsBy(BOT, "{\"fullDatabaseId\":\"7\",\"commit\":{\"oid\":\"sha1\"}}");
    approvalsBy(OTHER_BOT, "");

    var all = listing.list("auth", "o", "r", 1);

    assertEquals(listed.size() + 1, all.size());
    var approval = all.getFirst();
    assertEquals(7L, approval.id());
    assertEquals("APPROVED", approval.state());
    assertEquals("sha1", approval.commitId());
    assertEquals(BOT, approval.user().login());
    assertEquals(listed, all.subList(1, all.size()));
  }

  @Test
  void approvalsOfEveryBotLoginAreReadAndKeptOldestFirst() throws Exception {
    fullListing();
    approvalsBy(BOT, "{\"fullDatabaseId\":\"9\",\"commit\":{\"oid\":\"sha3\"}}");
    approvalsBy(
        OTHER_BOT,
        "{\"fullDatabaseId\":\"4\",\"commit\":{\"oid\":\"sha1\"}},"
            + "{\"fullDatabaseId\":\"6098573170\",\"commit\":{\"oid\":\"sha2\"}}");

    var all = listing.list("auth", "o", "r", 1);

    assertEquals(List.of(4L, 9L), all.stream().limit(2).map(ReviewResponse::id).toList());
    assertEquals(OTHER_BOT, all.getFirst().user().login());
    assertEquals(6_098_573_170L, all.getLast().id());
  }

  @Test
  void approvalNewerThanTheListedReviewsIsPutAfterThem() throws Exception {
    // A walk with no last page known can end before the newest reviews, so an approval the
    // listing lacks is not always older than the ones it holds.
    var listed = fullListing();
    ownReviewsBy(
        BOT,
        "{\"fullDatabaseId\":\"5000\",\"commit\":{\"oid\":\"sha3\"}}",
        "{\"fullDatabaseId\":\"7\",\"commit\":{\"oid\":\"sha1\"}}");
    approvalsBy(OTHER_BOT, "");

    var all = listing.list("auth", "o", "r", 1);

    assertEquals(7L, all.getFirst().id());
    assertEquals(listed, all.subList(1, all.size() - 1));
    assertEquals(5000L, all.getLast().id());
    assertEquals("APPROVED", all.getLast().state());
    assertEquals(
        all.stream().map(ReviewResponse::id).sorted().toList(),
        all.stream().map(ReviewResponse::id).toList());
  }

  @Test
  void dismissedReviewOfTheBotsFromBeforeTheListedReviewsIsPutInFrontAsDismissed()
      throws Exception {
    var listed = fullListing();
    ownReviewsBy(
        BOT,
        "{\"fullDatabaseId\":\"8\",\"commit\":{\"oid\":\"sha2\"}}",
        "{\"fullDatabaseId\":\"7\",\"commit\":{\"oid\":\"sha1\"}}");
    approvalsBy(OTHER_BOT, "");

    var all = listing.list("auth", "o", "r", 1);

    assertEquals(listed.size() + 2, all.size());
    assertEquals(7L, all.getFirst().id());
    assertEquals("DISMISSED", all.getFirst().state());
    assertEquals("sha1", all.getFirst().commitId());
    assertEquals(BOT, all.getFirst().user().login());
    assertEquals("APPROVED", all.get(1).state());
    assertEquals(listed, all.subList(2, all.size()));
  }

  private static final String DISMISSED_50 =
      "{\"fullDatabaseId\":\"50\",\"commit\":{\"oid\":\"sha5\"}}";

  /** The first answer for {@code login}: one approval, one dismissed review, and a page before. */
  private void firstPageOfManyDismissedBy(String login, String pageInfo) throws JacksonException {
    when(graphQLClient.execute(
            eq("auth"), argThat(request -> login.equals(request.variables().get("author")))))
        .thenReturn(
            json(
                "{\"data\":{\"repository\":{\"pullRequest\":{\"reviews\":{\"nodes\":["
                    + "{\"fullDatabaseId\":\"60\",\"commit\":{\"oid\":\"sha6\"}}"
                    + "],\"pageInfo\":{\"hasPreviousPage\":false}},\"dismissed\":{\"nodes\":["
                    + DISMISSED_50
                    + "],\"pageInfo\":"
                    + pageInfo
                    + "},\"pending\":{\"nodes\":[]}}}}}"));
  }

  private OngoingStubbing<JsonNode> dismissedBefore(String cursor) {
    return when(
        graphQLClient.execute(
            eq("auth"), argThat(request -> cursor.equals(request.variables().get("before")))));
  }

  private static List<Long> firstIds(List<ReviewResponse> all, int count) {
    return all.stream().limit(count).map(ReviewResponse::id).toList();
  }

  @Test
  void dismissedReviewsBeforeTheFirstPageOfThemAreReadToo() throws Exception {
    fullListing();
    approvalsBy(OTHER_BOT, "");
    firstPageOfManyDismissedBy(BOT, "{\"hasPreviousPage\":true,\"startCursor\":\"c1\"}");
    dismissedBefore("c1")
        .thenReturn(
            json(
                "{\"data\":{\"repository\":{\"pullRequest\":{\"dismissed\":{\"nodes\":["
                    + "{\"fullDatabaseId\":\"7\",\"commit\":{\"oid\":\"sha1\"}}"
                    + "],\"pageInfo\":{\"hasPreviousPage\":true,\"startCursor\":\"c2\"}}}}}}"));
    dismissedBefore("c2")
        .thenReturn(
            json(
                "{\"data\":{\"repository\":{\"pullRequest\":{\"dismissed\":{\"nodes\":["
                    + "{\"fullDatabaseId\":\"3\",\"commit\":{\"oid\":\"sha0\"}}"
                    + "],\"pageInfo\":{\"hasPreviousPage\":false,\"startCursor\":\"c3\"}}}}}}"));

    try (var log = CapturedLog.of(ReviewListing.class)) {
      var all = listing.list("auth", "o", "r", 1);

      assertEquals(List.of(3L, 7L, 50L, 60L), firstIds(all, 4));
      assertEquals("DISMISSED", all.getFirst().state());
      assertEquals("sha0", all.getFirst().commitId());
      assertEquals(BOT, all.getFirst().user().login());
      assertEquals(List.of(), log.at(Level.WARNING));
    }
    verify(graphQLClient, times(3))
        .execute(eq("auth"), argThat(request -> BOT.equals(request.variables().get("author"))));
    verify(graphQLClient)
        .execute(
            eq("auth"),
            argThat(
                request ->
                    "c1".equals(request.variables().get("before"))
                        && request.query().contains("before: $before")
                        && request.variables().get("last").equals(100)
                        && request.variables().get("number").equals(1)));
  }

  @Test
  void pageBeforeIsNotAskedForWithoutACursorToAskWith() throws Exception {
    fullListing();
    approvalsBy(OTHER_BOT, "");
    firstPageOfManyDismissedBy(BOT, "{\"hasPreviousPage\":true,\"startCursor\":null}");

    assertEquals(List.of(50L, 60L), firstIds(listing.list("auth", "o", "r", 1), 2));
    verify(graphQLClient, times(2)).execute(eq("auth"), any());
  }

  @Test
  void olderDismissedReviewsThatCannotBeReadKeepTheOnesAlreadyRead() throws Exception {
    fullListing();
    approvalsBy(OTHER_BOT, "");
    firstPageOfManyDismissedBy(BOT, "{\"hasPreviousPage\":true,\"startCursor\":\"c1\"}");
    dismissedBefore("c1").thenThrow(new WebApplicationException(502));

    try (var log = CapturedLog.of(ReviewListing.class)) {
      assertEquals(List.of(50L, 60L), firstIds(listing.list("auth", "o", "r", 1), 2));

      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      assertTrue(warnings.getFirst().contains("o/r #1"), warnings.getFirst());
      assertTrue(warnings.getFirst().contains("before its newest 100"), warnings.getFirst());
    }
  }

  @Test
  void olderDismissedAnswerWithoutTheListKeepsTheOnesAlreadyRead() throws Exception {
    fullListing();
    approvalsBy(OTHER_BOT, "");
    firstPageOfManyDismissedBy(BOT, "{\"hasPreviousPage\":true,\"startCursor\":\"c1\"}");
    dismissedBefore("c1")
        .thenReturn(json("{\"data\":{\"repository\":null},\"errors\":[{\"message\":\"nope\"}]}"));

    try (var log = CapturedLog.of(ReviewListing.class)) {
      assertEquals(List.of(50L, 60L), firstIds(listing.list("auth", "o", "r", 1), 2));

      assertEquals(1, log.at(Level.WARNING).size(), log.at(Level.WARNING).toString());
    }
  }

  @Test
  void dismissedReviewsAreReadForABoundedNumberOfPages() throws Exception {
    fullListing();
    approvalsBy(OTHER_BOT, "");
    // Every answer says there is a page before it.
    firstPageOfManyDismissedBy(BOT, "{\"hasPreviousPage\":true,\"startCursor\":\"c1\"}");

    try (var log = CapturedLog.of(ReviewListing.class)) {
      assertEquals(List.of(50L, 60L), firstIds(listing.list("auth", "o", "r", 1), 2));

      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      assertTrue(warnings.getFirst().contains("more than 1000 dismissed"), warnings.getFirst());
    }
    verify(graphQLClient, times(ReviewListing.MAX_DISMISSED_PAGES))
        .execute(eq("auth"), argThat(request -> BOT.equals(request.variables().get("author"))));
  }

  @Test
  void answerWithoutTheDismissedReviewsIsAFailedRead() throws Exception {
    var listed = fullListing();
    when(graphQLClient.execute(eq("auth"), any()))
        .thenReturn(
            json(
                "{\"data\":{\"repository\":{\"pullRequest\":{\"reviews\":{\"nodes\":[],\"pageInfo\":{\"hasPreviousPage\":false}}}}}}"));

    try (var log = CapturedLog.of(ReviewListing.class)) {
      assertEquals(listed, listing.list("auth", "o", "r", 1));

      assertEquals(1, log.at(Level.WARNING).size(), log.at(Level.WARNING).toString());
    }
  }

  /** One review as GitHub's GraphQL API answers it: the id is a {@code BigInt}, sent as text. */
  private static String node(long id, String sha) {
    return "{\"fullDatabaseId\":\"" + id + "\",\"commit\":{\"oid\":\"" + sha + "\"}}";
  }

  @Test
  void ownReviewsAreReadByTheIdGitHubKeepsNotTheOneItIsRemoving() throws Exception {
    // The answer GitHub gave for a real approval, with only the id field that is not deprecated.
    var listed = fullListing();
    ownReviewsBy(
        BOT, node(6_102_888_484L, "249708e4e7162146c52cebd188f123ab05a67a43"), node(7L, "sha1"));
    approvalsBy(OTHER_BOT, "");

    var all = listing.list("auth", "o", "r", 1);

    assertEquals(listed.size() + 2, all.size());
    assertEquals(7L, all.getFirst().id());
    assertEquals("DISMISSED", all.getFirst().state());
    assertEquals(6_102_888_484L, all.getLast().id());
    assertEquals("APPROVED", all.getLast().state());
    assertEquals("249708e4e7162146c52cebd188f123ab05a67a43", all.getLast().commitId());
    verify(graphQLClient, times(2))
        .execute(
            eq("auth"),
            argThat(
                request ->
                    request.query().contains("fullDatabaseId")
                        && !request.query().matches("(?s).*(?<![A-Za-z])databaseId.*")));
  }

  @Test
  void olderDismissedPagesAreReadByTheSameId() throws Exception {
    fullListing();
    approvalsBy(OTHER_BOT, "");
    when(graphQLClient.execute(
            eq("auth"), argThat(request -> BOT.equals(request.variables().get("author")))))
        .thenReturn(
            json(
                "{\"data\":{\"repository\":{\"pullRequest\":{\"reviews\":{\"nodes\":[],\"pageInfo\":{\"hasPreviousPage\":false}},"
                    + "\"dismissed\":{\"nodes\":["
                    + node(50L, "sha5")
                    + "],\"pageInfo\":{\"hasPreviousPage\":true,\"startCursor\":\"c1\"}},"
                    + "\"pending\":{\"nodes\":[]}}}}}"));
    dismissedBefore("c1")
        .thenReturn(
            json(
                "{\"data\":{\"repository\":{\"pullRequest\":{\"dismissed\":{\"nodes\":["
                    + node(7L, "sha1")
                    + "],\"pageInfo\":{\"hasPreviousPage\":false,\"startCursor\":\"c2\"}}}}}}"));

    assertEquals(List.of(7L, 50L), firstIds(listing.list("auth", "o", "r", 1), 2));
    verify(graphQLClient)
        .execute(
            eq("auth"),
            argThat(
                request ->
                    "c1".equals(request.variables().get("before"))
                        && request.query().contains("fullDatabaseId")
                        && !request.query().matches("(?s).*(?<![A-Za-z])databaseId.*")));
  }

  @Test
  void reviewWhoseIdCannotBeReadIsLeftOutWithAWarningAndTheOthersAreKept() throws Exception {
    fullListing();
    approvalsBy(OTHER_BOT, "");
    for (var unreadable :
        List.of(
            "{\"fullDatabaseId\":\"not a number\",\"commit\":{\"oid\":\"sha0\"}}",
            "{\"fullDatabaseId\":null,\"commit\":{\"oid\":\"sha0\"}}",
            "{\"fullDatabaseId\":\"99999999999999999999\",\"commit\":{\"oid\":\"sha0\"}}",
            "{\"commit\":{\"oid\":\"sha0\"}}")) {
      approvalsBy(BOT, unreadable + "," + node(7L, "sha1"));

      try (var log = CapturedLog.of(ReviewListing.class)) {
        var all = listing.list("auth", "o", "r", 1);

        assertEquals(7L, all.getFirst().id(), unreadable);
        assertEquals(ReviewListing.MAX_LISTED_REVIEWS + 1, all.size(), unreadable);
        var warnings = log.at(Level.WARNING);
        assertEquals(1, warnings.size(), unreadable + " " + warnings);
        assertTrue(warnings.getFirst().contains("o/r #1"), warnings.getFirst());
        assertTrue(warnings.getFirst().contains(BOT), warnings.getFirst());
      }
    }
  }

  /**
   * A review that carries its id under both names, the one GitHub is removing and the one it keeps,
   * so what the test shows does not depend on which of them is read.
   */
  private static String nodeWithBothIds(long id, String sha) {
    return "{\"databaseId\":"
        + id
        + ",\"fullDatabaseId\":\""
        + id
        + "\",\"commit\":{\"oid\":\""
        + sha
        + "\"}}";
  }

  private void readFailsFor(String login, RuntimeException failure) {
    when(graphQLClient.execute(
            eq("auth"), argThat(request -> login.equals(request.variables().get("author")))))
        .thenThrow(failure);
  }

  @Test
  void failedReadForOneLoginKeepsWhatWasReadForTheOther() throws Exception {
    // Whichever login's read fails, and whether it fails before or after the other's is made.
    for (var failing : List.of(BOT, OTHER_BOT)) {
      var read = failing.equals(BOT) ? OTHER_BOT : BOT;
      var listed = fullListing();
      ownReviewsBy(read, nodeWithBothIds(9L, "sha3"), nodeWithBothIds(7L, "sha1"));
      readFailsFor(failing, new WebApplicationException(502));

      try (var log = CapturedLog.of(ReviewListing.class)) {
        var all = listing.list("auth", "o", "r", 1);

        assertEquals(List.of(7L, 9L), firstIds(all, 2), failing);
        assertEquals("DISMISSED", all.getFirst().state());
        assertEquals("APPROVED", all.get(1).state());
        assertEquals(read, all.get(1).user().login());
        assertEquals(listed, all.subList(2, all.size()));
        var warnings = log.at(Level.WARNING);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("o/r #1"), warnings.getFirst());
        assertTrue(warnings.getFirst().contains(failing), warnings.getFirst());
        assertTrue(warnings.getFirst().contains("neither seen nor dismissed"), warnings.getFirst());
        assertFalse(warnings.getFirst().contains(read), warnings.getFirst());
      }
    }
  }

  @Test
  void answerWithoutTheListsForOneLoginKeepsWhatWasReadForTheOther() throws Exception {
    fullListing();
    approvalsBy(BOT, nodeWithBothIds(7L, "sha1"));
    when(graphQLClient.execute(
            eq("auth"), argThat(request -> OTHER_BOT.equals(request.variables().get("author")))))
        .thenReturn(json("{\"data\":{\"repository\":null},\"errors\":[{\"message\":\"nope\"}]}"));

    try (var log = CapturedLog.of(ReviewListing.class)) {
      var all = listing.list("auth", "o", "r", 1);

      assertEquals(7L, all.getFirst().id());
      assertEquals("APPROVED", all.getFirst().state());
      assertEquals(1, log.at(Level.WARNING).size(), log.at(Level.WARNING).toString());
    }
  }

  @Test
  void failedReadForEveryLoginIsOneWarningThatNamesThemAll() {
    var listed = fullListing();
    when(graphQLClient.execute(eq("auth"), any())).thenThrow(new WebApplicationException(502));

    try (var log = CapturedLog.of(ReviewListing.class)) {
      assertEquals(listed, listing.list("auth", "o", "r", 1));

      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      assertTrue(warnings.getFirst().contains(BOT), warnings.getFirst());
      assertTrue(warnings.getFirst().contains(OTHER_BOT), warnings.getFirst());
    }
    // A failure for the first login does not stop the read for the second.
    verify(graphQLClient, times(2)).execute(eq("auth"), any());
  }

  /** The answer for {@code login} with each of the three lists it is asked for. */
  private void ownReviewsBy(String login, String approved, String dismissed, String pending)
      throws JacksonException {
    when(graphQLClient.execute(
            eq("auth"), argThat(request -> login.equals(request.variables().get("author")))))
        .thenReturn(
            json(
                "{\"data\":{\"repository\":{\"pullRequest\":{\"reviews\":{\"nodes\":["
                    + approved
                    + "],\"pageInfo\":{\"hasPreviousPage\":false}},\"dismissed\":{\"nodes\":["
                    + dismissed
                    + "]},\"pending\":{\"nodes\":["
                    + pending
                    + "]}}}}}"));
  }

  @Test
  void pendingReviewOfTheBotsOutsideTheListedReviewsIsListedAsPending() throws Exception {
    // Older than every listed review, and newer than them all (a walk that stopped short).
    for (long id : new long[] {5L, 9_000_000L}) {
      for (var login : List.of(BOT, OTHER_BOT)) {
        var listed = fullListing();
        approvalsBy(BOT, "");
        approvalsBy(OTHER_BOT, "");
        ownReviewsBy(login, "", "", nodeWithBothIds(id, "sha4"));

        var all = listing.list("auth", "o", "r", 1);

        assertEquals(listed.size() + 1, all.size(), login + " " + id);
        var pending = id == 5L ? all.getFirst() : all.getLast();
        assertEquals(id, pending.id());
        assertEquals("PENDING", pending.state());
        assertEquals("sha4", pending.commitId());
        assertEquals(login, pending.user().login());
      }
    }
  }

  @Test
  void pendingReviewsAreAskedForInTheCallThatReadsTheApprovals() throws Exception {
    fullListing();
    ownReviewsBy(BOT, nodeWithBothIds(7L, "sha1"), "", nodeWithBothIds(8L, "sha2"));
    approvalsBy(OTHER_BOT, "");

    assertEquals(List.of(7L, 8L), firstIds(listing.list("auth", "o", "r", 1), 2));

    verify(graphQLClient, times(2)).execute(eq("auth"), any());
    verify(graphQLClient, times(2))
        .execute(
            eq("auth"),
            argThat(
                request ->
                    request.query().contains("states: [PENDING]")
                        && request.query().contains("states: [APPROVED]")));
  }

  @Test
  // A guard of the merge by review id: a pending review the listing already holds must not be
  // added again from the by-author read. It passes without that read too, which adds nothing.
  void pendingReviewAlreadyInTheListingIsNotAddedTwice() throws Exception {
    var listed = fullListing();
    listed.set(
        listed.size() - 1,
        ReviewResponse.builder(5_000L)
            .body("")
            .state("PENDING")
            .commitId("sha1")
            .user(new ReviewResponse.User(BOT))
            .build());
    ownReviewsBy(BOT, "", "", nodeWithBothIds(5_000L, "sha1"));
    approvalsBy(OTHER_BOT, "");

    assertEquals(listed, listing.list("auth", "o", "r", 1));
  }

  @Test
  void answerWithoutThePendingReviewsKeepsTheApprovalsAndSaysTheyWereNotChecked() throws Exception {
    fullListing();
    // The two lists the approvals need are there; only the pending one is not.
    when(graphQLClient.execute(
            eq("auth"), argThat(request -> BOT.equals(request.variables().get("author")))))
        .thenReturn(
            json(
                "{\"data\":{\"repository\":{\"pullRequest\":{\"reviews\":{\"nodes\":["
                    + nodeWithBothIds(8L, "sha2")
                    + "],\"pageInfo\":{\"hasPreviousPage\":false}},\"dismissed\":{\"nodes\":["
                    + nodeWithBothIds(7L, "sha1")
                    + "]},\"pending\":null}}},\"errors\":[{\"message\":\"nope\"}]}"));
    approvalsBy(OTHER_BOT, "");

    try (var log = CapturedLog.of(ReviewListing.class)) {
      assertEquals(List.of(7L, 8L), firstIds(listing.list("auth", "o", "r", 1), 2));

      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      assertTrue(warnings.getFirst().contains("o/r #1"), warnings.getFirst());
      assertTrue(warnings.getFirst().contains(BOT), warnings.getFirst());
      assertTrue(warnings.getFirst().contains("pending review"), warnings.getFirst());
    }
  }

  @Test
  void moreApprovalsThanOneAnswerHoldsAreNotTakenForAllOfThem() throws Exception {
    fullListing();
    approvalsBy(OTHER_BOT, "");
    when(graphQLClient.execute(
            eq("auth"), argThat(request -> BOT.equals(request.variables().get("author")))))
        .thenReturn(
            json(
                "{\"data\":{\"repository\":{\"pullRequest\":{\"reviews\":{\"nodes\":["
                    + nodeWithBothIds(7L, "sha1")
                    + "],\"pageInfo\":{\"hasPreviousPage\":true}},"
                    + "\"dismissed\":{\"nodes\":[]},\"pending\":{\"nodes\":[]}}}}}"));

    try (var log = CapturedLog.of(ReviewListing.class)) {
      assertEquals(7L, listing.list("auth", "o", "r", 1).getFirst().id());

      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      assertTrue(warnings.getFirst().contains("o/r #1"), warnings.getFirst());
      assertTrue(warnings.getFirst().contains("more than 100"), warnings.getFirst());
    }
    verify(graphQLClient, times(2))
        .execute(
            eq("auth"),
            argThat(
                request ->
                    request
                        .query()
                        .replaceAll("\\s+", " ")
                        .contains(
                            "states: [APPROVED]) { nodes { fullDatabaseId commit { oid } }"
                                + " pageInfo { hasPreviousPage } }")));
  }

  @Test
  void approvalAlreadyInTheListingIsNotAddedTwice() throws Exception {
    var listed = fullListing();
    listed.set(
        listed.size() - 1,
        ReviewResponse.builder(5_000L)
            .body("")
            .state("APPROVED")
            .commitId("sha1")
            .user(new ReviewResponse.User(BOT))
            .build());
    approvalsBy(
        BOT, "{\"fullDatabaseId\":\"5000\",\"commit\":{\"oid\":\"sha1\"}},{\"commit\":null}");
    approvalsBy(OTHER_BOT, "");

    assertEquals(listed, listing.list("auth", "o", "r", 1));
  }

  @Test
  void answerWithErrorsAndNoReviewsKeepsTheListingAndSaysAnOlderApprovalWasNotChecked()
      throws Exception {
    var listed = fullListing();
    when(graphQLClient.execute(eq("auth"), any()))
        .thenReturn(json("{\"data\":{\"repository\":null},\"errors\":[{\"message\":\"nope\"}]}"));

    try (var log = CapturedLog.of(ReviewListing.class)) {
      assertEquals(listed, listing.list("auth", "o", "r", 1));

      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      assertTrue(warnings.getFirst().contains("o/r #1"), warnings.getFirst());
      assertTrue(warnings.getFirst().contains("neither seen nor dismissed"), warnings.getFirst());
    }
  }

  @Test
  void failedReadOfTheOlderApprovalsKeepsTheListing() {
    var listed = fullListing();
    when(graphQLClient.execute(eq("auth"), any())).thenThrow(new WebApplicationException(502));

    assertEquals(listed, listing.list("auth", "o", "r", 1));
  }

  @Test
  void failedListingIsLeftToTheCaller() {
    when(reviewClient.listReviews("auth", ACCEPT, "o", "r", 1))
        .thenThrow(new WebApplicationException(502));

    assertThrows(WebApplicationException.class, () -> listing.list("auth", "o", "r", 1));
  }
}
