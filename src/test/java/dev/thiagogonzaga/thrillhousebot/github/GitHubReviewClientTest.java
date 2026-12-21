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
package dev.thiagogonzaga.thrillhousebot.github;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.CreatePullRequestCommentRequest;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.CreateReviewRequest;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.PullRequestComment;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.PullRequestCommentResponse;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReplyToReviewCommentRequest;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.lang.reflect.Method;
import java.util.List;
import java.util.logging.Level;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * Covers the default pagination loops. GitHub serves only 30 rows per page by default, so a
 * single-page fetch would silently truncate on a busy/long-lived PR: {@code
 * listPullRequestComments} feeds follow-up dedup, {@code /resolve} and the unresolved-status
 * backstop, and {@code listReviews} feeds first-review detection, the approve backstop, and
 * dismissing a stale pending bot review. Each walks pages of its {@code *_PER_PAGE} bounded by its
 * {@code MAX_*_PAGES}.
 */
class GitHubReviewClientTest {

  private static List<PullRequestComment> page(int count) {
    return IntStream.range(0, count)
        .mapToObj(
            i -> PullRequestComment.builder(i).path("src/Foo.java").body("comment " + i).build())
        .toList();
  }

  /** A mock whose default {@code listPullRequestComments} runs the real pagination loop. */
  private static GitHubReviewClient pagingClient() {
    var client = mock(GitHubReviewClient.class);
    when(client.listPullRequestComments(
            anyString(), anyString(), anyString(), anyString(), anyInt()))
        .thenCallRealMethod();
    return client;
  }

  @Test
  void walksEveryPageUntilAShortPage() {
    var client = pagingClient();
    when(client.listPullRequestCommentsPage("auth", "json", "o", "r", 7, 100, 1))
        .thenReturn(page(100));
    when(client.listPullRequestCommentsPage("auth", "json", "o", "r", 7, 100, 2))
        .thenReturn(page(100));
    when(client.listPullRequestCommentsPage("auth", "json", "o", "r", 7, 100, 3))
        .thenReturn(page(42));

    var all = client.listPullRequestComments("auth", "json", "o", "r", 7);

    // 242 comments across 3 pages — not silently truncated to the first page.
    assertEquals(242, all.size());
    verify(client).listPullRequestCommentsPage("auth", "json", "o", "r", 7, 100, 3);
    verify(client, never()).listPullRequestCommentsPage("auth", "json", "o", "r", 7, 100, 4);
  }

  @Test
  void stopsAfterOnePageWhenNotFull() {
    var client = pagingClient();
    when(client.listPullRequestCommentsPage("auth", "json", "o", "r", 7, 100, 1))
        .thenReturn(page(10));

    var all = client.listPullRequestComments("auth", "json", "o", "r", 7);

    assertEquals(10, all.size());
    verify(client, times(1))
        .listPullRequestCommentsPage(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt(), anyInt());
  }

  @Test
  void isBoundedByMaxPagesSoAFullLastPageCannotLoopForever() {
    var client = pagingClient();
    when(client.listPullRequestCommentsPage(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt(), anyInt()))
        .thenReturn(page(100));

    var all = client.listPullRequestComments("auth", "json", "o", "r", 7);

    assertEquals(100 * GitHubReviewClient.MAX_COMMENT_PAGES, all.size());
    verify(client, times(GitHubReviewClient.MAX_COMMENT_PAGES))
        .listPullRequestCommentsPage(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt(), anyInt());
  }

  @Test
  void toleratesANullPageWithoutFailing() {
    var client = pagingClient();
    when(client.listPullRequestCommentsPage("auth", "json", "o", "r", 7, 100, 1)).thenReturn(null);

    assertEquals(0, client.listPullRequestComments("auth", "json", "o", "r", 7).size());
  }

  private static List<ReviewResponse> reviewPage(int count) {
    return IntStream.range(0, count)
        .mapToObj(
            i ->
                ReviewResponse.builder(i)
                    .body("body")
                    .state("COMMENTED")
                    .commitId("sha")
                    .user(new ReviewResponse.User("u"))
                    .build())
        .toList();
  }

  /** A mock whose default {@code listReviews} runs the real pagination loop. */
  private static GitHubReviewClient reviewPagingClient() {
    var client = mock(GitHubReviewClient.class);
    when(client.listReviews(anyString(), anyString(), anyString(), anyString(), anyInt()))
        .thenCallRealMethod();
    return client;
  }

  @Test
  void walksEveryReviewPageUntilAShortPage() {
    var client = reviewPagingClient();
    when(client.listReviewsPage("auth", "json", "o", "r", 7, 100, 1)).thenReturn(reviewPage(100));
    when(client.listReviewsPage("auth", "json", "o", "r", 7, 100, 2)).thenReturn(reviewPage(30));

    var all = client.listReviews("auth", "json", "o", "r", 7);

    // 130 reviews across 2 pages — a pending bot review past page one is not missed.
    assertEquals(130, all.size());
    verify(client).listReviewsPage("auth", "json", "o", "r", 7, 100, 2);
    verify(client, never()).listReviewsPage("auth", "json", "o", "r", 7, 100, 3);
  }

  @Test
  void stopsAfterOneReviewPageWhenNotFull() {
    var client = reviewPagingClient();
    when(client.listReviewsPage("auth", "json", "o", "r", 7, 100, 1)).thenReturn(reviewPage(5));

    assertEquals(5, client.listReviews("auth", "json", "o", "r", 7).size());
    verify(client, times(1))
        .listReviewsPage(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt(), anyInt());
  }

  private static List<ReviewResponse> reviewPage(int page, int count) {
    return IntStream.range(0, count)
        .mapToObj(
            i ->
                ReviewResponse.builder(page * 1000L + i)
                    .body("body")
                    .state("COMMENTED")
                    .commitId("sha")
                    .user(new ReviewResponse.User("u"))
                    .build())
        .toList();
  }

  /** A paging client whose every page up to {@code last} is full, except a short last one. */
  private static GitHubReviewClient clientWithReviewPages(int last, int onLastPage) {
    var client = reviewPagingClient();
    when(client.listReviewsPage(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt(), anyInt()))
        .thenAnswer(
            call -> {
              int page = call.getArgument(6);
              return reviewPage(page, page < last ? 100 : page == last ? onLastPage : 0);
            });
    when(client.lastReviewPage("auth", "json", "o", "r", 7)).thenReturn(last);
    return client;
  }

  @Test
  void aListingOfExactlyTheFirstPagesIsReadWholeAndOnePageFurtherToSeeItEnds() {
    var client = clientWithReviewPages(GitHubReviewClient.MAX_REVIEW_PAGES, 100);

    List<ReviewResponse> all;
    try (var log = CapturedLog.of(GitHubReviewClient.class)) {
      all = client.listReviews("auth", "json", "o", "r", 7);

      // The header was right, and nothing says otherwise.
      assertEquals(List.of(), log.at(Level.WARNING));
    }

    assertEquals(100 * GitHubReviewClient.MAX_REVIEW_PAGES, all.size());
    assertEquals(1000L, all.getFirst().id());
    // A last page that is full does not show the listing ends there, so the next one is read.
    verify(client, times(GitHubReviewClient.MAX_REVIEW_PAGES + 1))
        .listReviewsPage(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt(), anyInt());
  }

  @Test
  void aListingPastTheFirstPagesReturnsItsNewestReviewsOldestFirst() {
    var client = clientWithReviewPages(12, 30);

    var all = client.listReviews("auth", "json", "o", "r", 7);

    // 1,130 reviews: the newest 1,000 are kept, so the oldest 130 are the ones left out.
    assertEquals(1000, all.size());
    assertEquals(2030L, all.getFirst().id());
    assertEquals(12029L, all.getLast().id());
    assertEquals(
        all.stream().map(ReviewResponse::id).sorted().toList(),
        all.stream().map(ReviewResponse::id).toList());
  }

  @Test
  void aListingFarPastTheFirstPagesReadsOnlyItsLastPages() {
    var client = clientWithReviewPages(40, 1);

    var all = client.listReviews("auth", "json", "o", "r", 7);

    assertEquals(1000, all.size());
    assertEquals(30001L, all.getFirst().id());
    assertEquals(40000L, all.getLast().id());
    verify(client, never()).listReviewsPage("auth", "json", "o", "r", 7, 100, 11);
    verify(client, never()).listReviewsPage("auth", "json", "o", "r", 7, 100, 29);
    verify(client).listReviewsPage("auth", "json", "o", "r", 7, 100, 30);
  }

  private static void verifyPageReads(GitHubReviewClient client, int reads, String where) {
    verify(client, times(reads).description(where))
        .listReviewsPage(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt(), anyInt());
  }

  /** The ids {@link #clientWithReviewPages} serves, oldest first, cut to the newest 1,000. */
  private static List<Long> newestIds(int last, int onLastPage) {
    var ids =
        IntStream.rangeClosed(1, last)
            .boxed()
            .flatMap(
                page ->
                    reviewPage(page, page < last ? 100 : onLastPage).stream()
                        .map(ReviewResponse::id))
            .toList();
    return ids.subList(Math.max(0, ids.size() - 1000), ids.size());
  }

  @Test
  void aListingFarPastTheFirstPagesDoesNotReadPagesItWillNotKeep() {
    var client = clientWithReviewPages(22, 50);

    var all = client.listReviews("auth", "json", "o", "r", 7);

    assertEquals(newestIds(22, 50), all.stream().map(ReviewResponse::id).toList());
    // The first page says the listing is long, the header says how long, and the pages at the
    // end are read: none of the pages between is.
    verifyPageReads(client, 12, "page 1 and pages 12 to 22");
    for (int page = 2; page <= 11; page++) {
      verify(client, never()).listReviewsPage("auth", "json", "o", "r", 7, 100, page);
    }
    verify(client, times(1)).lastReviewPage("auth", "json", "o", "r", 7);
  }

  @Test
  void pageReadsAreBoundedWhateverTheLengthOfTheListing() {
    // The first page, one more page than is kept, and one after a last page that is full.
    int bound = GitHubReviewClient.MAX_REVIEW_PAGES + 3;
    for (int last : new int[] {2, 3, 10, 11, 12, 13, 21, 22, 23, 40, 500, 5_000}) {
      for (int onLastPage : new int[] {1, 100}) {
        var client = clientWithReviewPages(last, onLastPage);
        var where = last + " pages, " + onLastPage + " on the last";

        var all = client.listReviews("auth", "json", "o", "r", 7);

        assertEquals(
            newestIds(last, onLastPage), all.stream().map(ReviewResponse::id).toList(), where);
        verify(client, atMost(bound).description(where))
            .listReviewsPage(
                anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt(), anyInt());
        verify(client, atMost(1).description(where)).lastReviewPage("auth", "json", "o", "r", 7);
      }
    }
  }

  @Test
  void aListingOfOnePageThatIsNotFullReadsNoHeader() {
    var client = clientWithReviewPages(1, 99);

    assertEquals(99, client.listReviews("auth", "json", "o", "r", 7).size());

    verifyPageReads(client, 1, "one short page");
    verify(client, never())
        .lastReviewPage(anyString(), anyString(), anyString(), anyString(), anyInt());
  }

  @Test
  void pageReadsWithNoLastPageKnownAreBoundedToo() {
    var client = clientWithReviewPages(5_000, 100);
    when(client.lastReviewPage("auth", "json", "o", "r", 7))
        .thenReturn(GitHubReviewClient.LAST_PAGE_UNKNOWN);

    client.listReviews("auth", "json", "o", "r", 7);

    verifyPageReads(
        client,
        GitHubReviewClient.MAX_REVIEW_PAGES + GitHubReviewClient.MAX_UNGUIDED_REVIEW_PAGES,
        "the forward walk");
  }

  /**
   * A paging client that serves {@code reviews} reviews, 100 a page, while the header claims that
   * {@code claimedLast} is the last page.
   */
  private static GitHubReviewClient clientWhoseHeaderIsWrong(int reviews, int claimedLast) {
    var client = reviewPagingClient();
    when(client.listReviewsPage(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt(), anyInt()))
        .thenAnswer(
            call -> {
              int page = call.getArgument(6);
              int before = (page - 1) * 100;
              return reviewPage(page, Math.clamp(reviews - before, 0, 100));
            });
    when(client.lastReviewPage("auth", "json", "o", "r", 7)).thenReturn(claimedLast);
    return client;
  }

  /** The ids of {@code reviews} reviews as {@link #clientWhoseHeaderIsWrong} serves them. */
  private static List<Long> servedIds(int reviews) {
    int last = (reviews + 99) / 100;
    return newestIds(last, reviews - (last - 1) * 100);
  }

  private static List<Long> ids(List<ReviewResponse> reviews) {
    return reviews.stream().map(ReviewResponse::id).toList();
  }

  /** The most page reads a listing may cost when the header proves wrong: both walks. */
  private static final int PAGE_READS_WITH_A_WRONG_HEADER =
      1
          + GitHubReviewClient.MAX_REVIEW_PAGES
          + 1
          + GitHubReviewClient.MAX_REVIEW_PAGES
          + GitHubReviewClient.MAX_UNGUIDED_REVIEW_PAGES;

  private static void verifyPageReadsAtMost(GitHubReviewClient client, int reads, String where) {
    verify(client, atMost(reads).description(where))
        .listReviewsPage(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt(), anyInt());
  }

  @Test
  void headerThatNamesAPageFarPastTheEndDoesNotEmptyTheListing() {
    // 130 reviews on two pages; the header says thirty. The pages near thirty are empty.
    var client = clientWhoseHeaderIsWrong(130, 30);

    var all = client.listReviews("auth", "json", "o", "r", 7);

    assertEquals(servedIds(130), ids(all));
    verifyPageReadsAtMost(client, PAGE_READS_WITH_A_WRONG_HEADER, "130 reviews, header says 30");
  }

  @Test
  void headerThatNamesAPagePastTheEndDoesNotCutAListingAtTheLimitShort() {
    // 1,250 reviews on thirteen pages; the header says fourteen. A result under 1,000 would be
    // taken for every review there is, and the bot's own reviews would not be read apart.
    var client = clientWhoseHeaderIsWrong(1_250, 14);

    var all = client.listReviews("auth", "json", "o", "r", 7);

    assertEquals(1_000, all.size());
    assertEquals(servedIds(1_250), ids(all));
    verifyPageReadsAtMost(client, PAGE_READS_WITH_A_WRONG_HEADER, "1,250 reviews, header says 14");
  }

  @Test
  void headerThatNamesAPageBeforeTheEndDoesNotLeaveTheNewestReviewsUnread() {
    // 340 reviews on four pages; the header says three, and page three is full.
    var client = clientWhoseHeaderIsWrong(340, 3);

    var all = client.listReviews("auth", "json", "o", "r", 7);

    assertEquals(servedIds(340), ids(all));
    verify(client).listReviewsPage("auth", "json", "o", "r", 7, 100, 4);
    try (var log = CapturedLog.of(GitHubReviewClient.class)) {
      client.listReviews("auth", "json", "o", "r", 7);

      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      assertTrue(warnings.getFirst().contains("reviews follow that page"), warnings.getFirst());
    }
    verifyPageReadsAtMost(client, PAGE_READS_WITH_A_WRONG_HEADER, "340 reviews, header says 3");
  }

  @Test
  void aShortListingIsNeverReturnedAsCompleteWhateverTheHeaderClaims() {
    for (int reviews : new int[] {100, 130, 200, 340, 990, 1_000, 1_001, 1_250, 2_500, 4_000}) {
      int real = (reviews + 99) / 100;
      for (int claimed : new int[] {1, 2, 3, real - 1, real, real + 1, real + 11, 30, 400}) {
        if (claimed < 1) {
          continue;
        }
        var client = clientWhoseHeaderIsWrong(reviews, claimed);
        var where = reviews + " reviews, header says " + claimed;

        var all = client.listReviews("auth", "json", "o", "r", 7);

        assertEquals(servedIds(reviews), ids(all), where);
        verifyPageReadsAtMost(client, PAGE_READS_WITH_A_WRONG_HEADER, where);
      }
    }
  }

  @Test
  void walkPastAFullLastPageIsBoundedAndSaysThatItStoppedShort() {
    // The header says three pages and every page there is comes back full.
    var client = clientWhoseHeaderIsWrong(1_000_000, 3);

    try (var log = CapturedLog.of(GitHubReviewClient.class)) {
      var all = client.listReviews("auth", "json", "o", "r", 7);

      // A result of the full size, so the caller still reads the bot's own reviews apart.
      assertEquals(1_000, all.size());
      var warnings = log.at(Level.WARNING);
      assertTrue(
          warnings.stream().anyMatch(warning -> warning.contains("without reaching the end")),
          warnings.toString());
    }
    verifyPageReadsAtMost(client, PAGE_READS_WITH_A_WRONG_HEADER, "no end in reach");
  }

  @Test
  void headerReadThatGitHubRefusesFallsBackToTheForwardWalk() {
    // What a server that does not answer HEAD on this route gives: 405, or 404.
    for (int status : new int[] {405, 404, 501}) {
      var client = clientWithReviewPages(13, 40);
      when(client.lastReviewPage(anyString(), anyString(), anyString(), anyString(), anyInt()))
          .thenCallRealMethod();
      var refused = reviewHeaders(status, null);
      when(client.lastReviewPageOnce("auth", "json", "o", "r", 7, 100)).thenReturn(refused);

      var all = client.listReviews("auth", "json", "o", "r", 7);

      assertEquals(newestIds(13, 40), ids(all), "HEAD answered " + status);
    }
  }

  private static Response reviewHeaders(int status, String link) {
    var response = mock(Response.class);
    when(response.getStatus()).thenReturn(status);
    when(response.getHeaderString("Link")).thenReturn(link);
    return response;
  }

  private static GitHubReviewClient lastPageClient(Response headers) {
    var client = mock(GitHubReviewClient.class);
    when(client.lastReviewPage(anyString(), anyString(), anyString(), anyString(), anyInt()))
        .thenCallRealMethod();
    when(client.lastReviewPageOnce("auth", "json", "o", "r", 7, 100)).thenReturn(headers);
    return client;
  }

  @Test
  void lastReviewPageIsReadFromTheLinkHeaderAndTheResponseClosed() {
    var headers =
        reviewHeaders(
            200,
            "<https://api.github.com/repositories/1/pulls/7/reviews?per_page=100&page=2>;"
                + " rel=\"next\","
                + " <https://api.github.com/repositories/1/pulls/7/reviews?per_page=100&page=37>;"
                + " rel=\"last\"");

    assertEquals(37, lastPageClient(headers).lastReviewPage("auth", "json", "o", "r", 7));
    verify(headers).close();
  }

  @Test
  void headerThatNamesNoLastPageLeavesItUnknown() {
    assertEquals(
        GitHubReviewClient.LAST_PAGE_UNKNOWN,
        lastPageClient(reviewHeaders(200, null)).lastReviewPage("auth", "json", "o", "r", 7));
    assertEquals(
        GitHubReviewClient.LAST_PAGE_UNKNOWN,
        GitHubReviewClient.lastPage("<https://x/reviews?page=2>; rel=\"next\""));
  }

  @Test
  void lastPageIsReadWhereverThePageParameterStandsInTheQuery() {
    assertEquals(
        12, GitHubReviewClient.lastPage("<https://x/reviews?per_page=100&page=12>; rel=\"last\""));
    assertEquals(
        12, GitHubReviewClient.lastPage("<https://x/reviews?page=12&per_page=100>; rel=\"last\""));
    assertEquals(
        12,
        GitHubReviewClient.lastPage(
            "<https://x/reviews?per_page=100&page=12&direction=asc#top>; rel=\"last\""));
    assertEquals(12, GitHubReviewClient.lastPage("<https://x/reviews?page=12#top>; rel=\"last\""));
  }

  @Test
  void lastPageIsReadFromTheLastLinkWhereverItStandsAmongTheLinks() {
    assertEquals(
        40,
        GitHubReviewClient.lastPage(
            "<https://x/reviews?page=40>; rel=\"last\", <https://x/reviews?page=2>; rel=\"next\","
                + " <https://x/reviews?page=1>; rel=\"first\""));
  }

  @Test
  void lastPageIsReadWhateverTheSpacingAndTheFormOfTheRelation() {
    assertEquals(9, GitHubReviewClient.lastPage("<https://x/r?page=9>;rel=\"last\""));
    assertEquals(9, GitHubReviewClient.lastPage("<https://x/r?page=9> ; rel = \"last\""));
    assertEquals(9, GitHubReviewClient.lastPage("<https://x/r?page=9>; rel=last"));
    assertEquals(9, GitHubReviewClient.lastPage("<https://x/r?page=9>; REL=\"Last\""));
    assertEquals(9, GitHubReviewClient.lastPage("<https://x/r?page=9>; rel=\"next last\""));
    assertEquals(
        9, GitHubReviewClient.lastPage("<https://x/r?page=9>; title=\"end\"; rel=\"last\""));
  }

  @Test
  void relationTextInsideAnotherParametersValueIsNotTheLinksRelation() {
    var last = ", <https://x/r?page=40>; rel=\"last\"";
    for (var first :
        List.of(
            "<https://x/r?page=1>; title=\"my rel=last note\"",
            "<https://x/r?page=1>; title=\"a; rel=last\"",
            "<https://x/r?page=1>; title=\"a, <https://x/r?page=3>; rel=last\"",
            "<https://x/r?page=1>; title=\"a\\\"; rel=last; b=\\\"c\"",
            "<https://x/r?page=1>; title=\"a\"; anchor; rel=\"next\"")) {
      assertEquals(40, GitHubReviewClient.lastPage(first + last), first);
      assertEquals(GitHubReviewClient.LAST_PAGE_UNKNOWN, GitHubReviewClient.lastPage(first), first);
    }
  }

  @Test
  void onlyTheFirstRelationParameterOfALinkCounts() {
    assertEquals(
        GitHubReviewClient.LAST_PAGE_UNKNOWN,
        GitHubReviewClient.lastPage("<https://x/r?page=9>; rel=\"next\"; rel=\"last\""));
    assertEquals(
        GitHubReviewClient.LAST_PAGE_UNKNOWN,
        GitHubReviewClient.lastPage("<https://x/r?page=9>; rel; rel=\"last\""));
    assertEquals(
        GitHubReviewClient.LAST_PAGE_UNKNOWN,
        GitHubReviewClient.lastPage("<https://x/r?page=9>; rel=; rel=\"last\""));
  }

  @Test
  void emptyElementsBetweenTheLinksAreSkipped() {
    assertEquals(
        9,
        GitHubReviewClient.lastPage(
            ", <https://x/r?page=2>; rel=\"next\",, <https://x/r?page=9>; rel=\"last\","));
  }

  @Test
  void headerThatCannotBeReadLeavesTheLastPageUnknown() {
    for (var header :
        List.of(
            "",
            "garbage",
            "<https://x/r?per_page=100>; rel=\"last\"",
            "<https://x/r?page=abc>; rel=\"last\"",
            "<https://x/r?mypage=9>; rel=\"last\"",
            "<https://x/r?page=9>; rel=\"latest\"",
            "<https://x/r?page=9>; title=\"last\"",
            "<https://x/r?page=9>",
            // A quote that is never closed, a parameter with no name, and text that is no link
            // before the link: what follows is not read as a link.
            "<https://x/r?page=1>; title=\"open, <https://x/r?page=9>; rel=last",
            "<https://x/r?page=9>; =\"a\"; rel=\"last\"",
            "<https://x/r?page=9>; title=\"a; rel=last",
            "<https://x/r?page=9> rel=\"last\"",
            "next <https://x/r?page=9>; rel=\"last\"")) {
      assertEquals(
          GitHubReviewClient.LAST_PAGE_UNKNOWN, GitHubReviewClient.lastPage(header), header);
    }
  }

  @Test
  void fullFirstPagesWithNoLastPageKnownAreWalkedForwardToTheNewestReviews() {
    var client = clientWithReviewPages(13, 40);
    when(client.lastReviewPage("auth", "json", "o", "r", 7))
        .thenReturn(GitHubReviewClient.LAST_PAGE_UNKNOWN);

    var all = client.listReviews("auth", "json", "o", "r", 7);

    // 1,240 reviews: the walk goes on to the short page, and the newest 1,000 are kept.
    assertEquals(1000, all.size());
    assertEquals(3040L, all.getFirst().id());
    assertEquals(13039L, all.getLast().id());
    verify(client, never()).listReviewsPage("auth", "json", "o", "r", 7, 100, 14);
  }

  @Test
  void aFailedLastPageReadWalksForwardInsteadOfFailingTheListing() {
    for (RuntimeException failure :
        List.of(new WebApplicationException(502), new ProcessingException("timed out"))) {
      var client = clientWithReviewPages(13, 40);
      when(client.lastReviewPage("auth", "json", "o", "r", 7)).thenThrow(failure);

      var all = client.listReviews("auth", "json", "o", "r", 7);

      assertEquals(1000, all.size());
      assertEquals(3040L, all.getFirst().id());
      assertEquals(13039L, all.getLast().id());
    }
  }

  @Test
  void forwardWalkWithNoLastPageKnownIsBoundedAndStillReturnsAFullListing() {
    var client = clientWithReviewPages(500, 100);
    when(client.lastReviewPage("auth", "json", "o", "r", 7))
        .thenReturn(GitHubReviewClient.LAST_PAGE_UNKNOWN);

    var all = client.listReviews("auth", "json", "o", "r", 7);

    int end = GitHubReviewClient.MAX_REVIEW_PAGES + GitHubReviewClient.MAX_UNGUIDED_REVIEW_PAGES;
    assertEquals(1000, all.size());
    assertEquals(end * 1000L + 99, all.getLast().id());
    verify(client, never()).listReviewsPage("auth", "json", "o", "r", 7, 100, end + 1);
  }

  @Test
  void aPageThatDoesNotComeFailsTheForwardWalkTooAndIsNeverTakenForTheEnd() {
    // With no last page known, with a header that proved wrong, and past a full last page.
    for (int claimedLast : new int[] {GitHubReviewClient.LAST_PAGE_UNKNOWN, 400, 2}) {
      var client = clientWhoseHeaderIsWrong(500, claimedLast);
      when(client.listReviewsPage("auth", "json", "o", "r", 7, 100, 3)).thenReturn(null);

      // 500 reviews, and the third page does not come: 200 reviews are not the listing.
      var failure =
          assertThrows(
              ProcessingException.class,
              () -> client.listReviews("auth", "json", "o", "r", 7),
              "header says " + claimedLast);

      assertEquals("Reviews page 3 of o/r#7 did not come", failure.getMessage());
    }
  }

  @Test
  void aPageThatDoesNotComeBeforeTheKnownLastPageFailsTheListing() {
    // Page 11 follows the first pages; page 35 follows a jump, with the first pages dropped; page
    // 40 is the last one itself.
    for (int[] lastAndMissing : new int[][] {{21, 11}, {40, 35}, {40, 40}}) {
      var client = clientWithReviewPages(lastAndMissing[0], 100);
      when(client.listReviewsPage("auth", "json", "o", "r", 7, 100, lastAndMissing[1]))
          .thenReturn(null);

      var failure =
          assertThrows(
              ProcessingException.class, () -> client.listReviews("auth", "json", "o", "r", 7));

      assertEquals(
          "Reviews page "
              + lastAndMissing[1]
              + " of "
              + lastAndMissing[0]
              + " of o/r#7 did not come",
          failure.getMessage());
    }
  }

  @Test
  void lastReviewPageFailsWhenTheHeadersAreNotServed() {
    var client = lastPageClient(reviewHeaders(502, null));

    var failure =
        assertThrows(
            WebApplicationException.class,
            () -> client.lastReviewPage("auth", "json", "o", "r", 7));
    assertEquals(502, failure.getResponse().getStatus());
  }

  @Test
  void aFirstPageThatDoesNotComeFailsTheListingAndIsNotAPullRequestWithoutReviews() {
    var client = reviewPagingClient();
    when(client.listReviewsPage("auth", "json", "o", "r", 7, 100, 1)).thenReturn(null);

    var failure =
        assertThrows(
            ProcessingException.class, () -> client.listReviews("auth", "json", "o", "r", 7));

    assertEquals("Reviews page 1 of o/r#7 did not come", failure.getMessage());
  }

  @Test
  void aPullRequestWithoutReviewsListsAsEmpty() {
    var client = reviewPagingClient();
    when(client.listReviewsPage("auth", "json", "o", "r", 7, 100, 1)).thenReturn(List.of());

    assertEquals(List.of(), client.listReviews("auth", "json", "o", "r", 7));
  }

  // GitHub's hard body limit and the notice appended on truncation, as literals (see the comment
  // client test) so the boundary and wording are pinned independently of the production constants.
  private static final int MAX = 65_536;
  private static final String NOTICE = "\n\n… (truncated at GitHub's 65,536-character limit)";

  private static String repeat(char c, int n) {
    return String.valueOf(c).repeat(n);
  }

  @Test
  void reviewBodyOverTheLimitIsTruncatedWithAnHonestNotice() {
    var body = repeat('a', MAX + 5_000);

    var capped = new CreateReviewRequest("sha", body, "COMMENT", List.of()).body();

    assertEquals(MAX, capped.length(), "over-long review body must be capped to exactly the limit");
    assertTrue(capped.endsWith(NOTICE));
  }

  @Test
  void reviewBodyAtTheLimitIsNotTruncated() {
    var body = repeat('a', MAX);

    var capped = new CreateReviewRequest("sha", body, "COMMENT", List.of()).body();

    assertEquals(MAX, capped.length());
    assertEquals(body, capped, "a review body exactly at the limit passes through byte-identical");
  }

  @Test
  void reviewBodyOneOverTheLimitIsTruncated() {
    var capped = new CreateReviewRequest("sha", repeat('a', MAX + 1), "COMMENT", List.of()).body();

    assertEquals(MAX, capped.length());
    assertTrue(capped.endsWith(NOTICE));
  }

  @Test
  void inlineCommentBodyOverTheLimitIsTruncatedWithAnHonestNotice() {
    var body = repeat('a', MAX + 5_000);

    var capped =
        new CreatePullRequestCommentRequest("sha", body, "src/Foo.java", 1, "RIGHT", null, null)
            .body();

    assertEquals(MAX, capped.length());
    assertTrue(capped.endsWith(NOTICE));
  }

  @Test
  void inlineCommentBodyUnderTheLimitPassesThroughUnchanged() {
    var body = "a normal inline comment";

    var capped =
        new CreatePullRequestCommentRequest("sha", body, "src/Foo.java", 1, "RIGHT", null, null)
            .body();

    assertSame(body, capped);
  }

  @Test
  void replyBodyOverTheLimitIsTruncatedWithAnHonestNotice() {
    var capped = new ReplyToReviewCommentRequest(repeat('a', MAX + 5_000)).body();

    assertEquals(MAX, capped.length());
    assertTrue(capped.endsWith(NOTICE));
  }

  @Test
  void replyBodyUnderTheLimitPassesThroughUnchanged() {
    var body = "a normal reply";

    assertSame(body, new ReplyToReviewCommentRequest(body).body());
  }

  /**
   * A 403 that GitHub sends while throttling a write, carrying a {@code Retry-After} of zero so the
   * backoff is real but instant. {@link GitHubWriteRetryTest} pins the waiting itself.
   */
  private static WebApplicationException throttledNow() {
    return new WebApplicationException(
        Response.status(403)
            .header("Retry-After", "0")
            .entity("{\"message\":\"You have exceeded a secondary rate limit.\"}")
            .build());
  }

  @Test
  void createReviewRepostsAThrottledReviewRatherThanLosingTheGeneration() {
    var client = mock(GitHubReviewClient.class);
    when(client.createReview(anyString(), anyString(), anyString(), anyString(), anyInt(), any()))
        .thenCallRealMethod();
    var request = new CreateReviewRequest("sha", "the generated review", "COMMENT", List.of());
    var posted =
        ReviewResponse.builder(7)
            .body("the generated review")
            .state("COMMENTED")
            .commitId("sha")
            .build();
    when(client.createReviewOnce("auth", "json", "o", "r", 7, request))
        .thenThrow(throttledNow())
        .thenReturn(posted);

    assertSame(posted, client.createReview("auth", "json", "o", "r", 7, request));
    verify(client, times(2)).createReviewOnce("auth", "json", "o", "r", 7, request);
  }

  @Test
  void createPullRequestCommentRepostsAThrottledInlineFinding() {
    var client = mock(GitHubReviewClient.class);
    when(client.createPullRequestComment(
            anyString(), anyString(), anyString(), anyString(), anyInt(), any()))
        .thenCallRealMethod();
    var request =
        new CreatePullRequestCommentRequest(
            "sha", "the finding", "src/Foo.java", 12, "RIGHT", null, null);
    var posted = new PullRequestCommentResponse(3, "the finding", "src/Foo.java", 12);
    when(client.createPullRequestCommentOnce("auth", "json", "o", "r", 7, request))
        .thenThrow(throttledNow())
        .thenReturn(posted);

    assertSame(posted, client.createPullRequestComment("auth", "json", "o", "r", 7, request));
    verify(client, times(2)).createPullRequestCommentOnce("auth", "json", "o", "r", 7, request);
  }

  @Test
  void replyToReviewCommentRepostsAThrottledReply() {
    var client = mock(GitHubReviewClient.class);
    when(client.replyToReviewComment(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong(), any()))
        .thenCallRealMethod();
    var request = new ReplyToReviewCommentRequest("the generated reply");
    var posted = new PullRequestCommentResponse(5, "the generated reply", "src/Foo.java", 12);
    when(client.replyToReviewCommentOnce("auth", "json", "o", "r", 7, 3L, request))
        .thenThrow(throttledNow())
        .thenReturn(posted);

    assertSame(posted, client.replyToReviewComment("auth", "json", "o", "r", 7, 3L, request));
    verify(client, times(2)).replyToReviewCommentOnce("auth", "json", "o", "r", 7, 3L, request);
  }

  @Test
  void submitReviewOnceUsesPostPerGitHubRest() throws Exception {
    Method method =
        GitHubReviewClient.class.getMethod(
            "submitReviewOnce",
            String.class,
            String.class,
            String.class,
            String.class,
            int.class,
            long.class,
            GitHubReviewClient.SubmitReviewRequest.class);
    assertTrue(method.isAnnotationPresent(POST.class));
  }

  @Test
  void dismissReviewSendsTheMessageWithTheDismissEvent() {
    var client = mock(GitHubReviewClient.class);
    when(client.dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong(), anyString()))
        .thenCallRealMethod();
    var dismissed =
        ReviewResponse.builder(9L)
            .body("")
            .state("DISMISSED")
            .commitId("sha")
            .nodeId("PRR_9")
            .build();
    when(client.dismissReviewOnce(
            "auth",
            "json",
            "o",
            "r",
            7,
            9L,
            new GitHubReviewClient.DismissReviewRequest("no longer approved", "DISMISS")))
        .thenReturn(dismissed);

    assertSame(
        dismissed, client.dismissReview("auth", "json", "o", "r", 7, 9L, "no longer approved"));
  }

  @Test
  void dismissReviewOnceIsAPutOnTheDismissalsRoute() throws Exception {
    Method method =
        GitHubReviewClient.class.getMethod(
            "dismissReviewOnce",
            String.class,
            String.class,
            String.class,
            String.class,
            int.class,
            long.class,
            GitHubReviewClient.DismissReviewRequest.class);

    assertTrue(method.isAnnotationPresent(PUT.class));
    assertEquals(
        "/repos/{owner}/{repo}/pulls/{pullNumber}/reviews/{reviewId}/dismissals",
        method.getAnnotation(Path.class).value());
  }

  @Test
  void deletePullRequestCommentDeletesThroughTheSingleAttempt() {
    var client = mock(GitHubReviewClient.class);
    doCallRealMethod()
        .when(client)
        .deletePullRequestComment(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong());

    client.deletePullRequestComment("auth", "json", "o", "r", 7, 41L);

    verify(client).deletePullRequestCommentOnce("auth", "json", "o", "r", 41L);
  }

  @Test
  void deletePullRequestCommentOnceIsADeleteOnTheCommentRoute() throws Exception {
    Method method =
        GitHubReviewClient.class.getMethod(
            "deletePullRequestCommentOnce",
            String.class,
            String.class,
            String.class,
            String.class,
            long.class);

    assertTrue(method.isAnnotationPresent(DELETE.class));
    assertEquals(
        "/repos/{owner}/{repo}/pulls/comments/{commentId}",
        method.getAnnotation(Path.class).value());
  }

  @Test
  void getReviewReadsOneReviewThroughTheSingleAttempt() {
    var client = mock(GitHubReviewClient.class);
    when(client.getReview(anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong()))
        .thenCallRealMethod();
    var review =
        ReviewResponse.builder(9L)
            .body("")
            .state("PENDING")
            .commitId("sha")
            .nodeId("PRR_9")
            .build();
    when(client.getReviewOnce("auth", "json", "o", "r", 7, 9L)).thenReturn(review);

    assertSame(review, client.getReview("auth", "json", "o", "r", 7, 9L));
  }

  @Test
  void aReviewResponseReadsItsGraphQLNodeId() throws Exception {
    var review =
        TestMappers.strict()
            .readValue(
                "{\"id\":9,\"body\":\"\",\"state\":\"PENDING\",\"commit_id\":\"sha\","
                    + "\"user\":null,\"node_id\":\"PRR_kwDO\"}",
                ReviewResponse.class);

    assertEquals("PRR_kwDO", review.nodeId());
    assertEquals(9L, review.id());
    assertNull(
        ReviewResponse.builder(1L).body("").state("COMMENTED").commitId("sha").build().nodeId());
  }
}
