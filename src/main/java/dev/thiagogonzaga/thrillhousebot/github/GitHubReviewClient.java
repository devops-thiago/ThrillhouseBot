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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;
import org.slf4j.LoggerFactory;

@RegisterRestClient(configKey = "github-api")
@RegisterProvider(GitHubErrorLogger.class)
@RegisterProvider(GitHubRestClientOptions.class)
public interface GitHubReviewClient {

  /** One HTTP attempt at posting a review. Callers want {@link #createReview} instead. */
  @POST
  @Path("/repos/{owner}/{repo}/pulls/{pullNumber}/reviews")
  @Produces(MediaType.APPLICATION_JSON)
  @Consumes(MediaType.APPLICATION_JSON)
  ReviewResponse createReviewOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("pullNumber") int pullNumber,
      CreateReviewRequest request);

  /**
   * Posts the review, backing off and reposting while GitHub is throttling (#568). The review body
   * and every inline finding in it are the run's model output, so a throttled 403 here discards the
   * whole generation. See {@link GitHubWriteRetry} for why the repeat cannot post it twice.
   *
   * <p>The review body is the second surface that can carry a dropped-post notice (#578): it lands
   * in the pull request's conversation, so a reply GitHub threw away earlier is announced here when
   * a review is what comes next.
   */
  default ReviewResponse createReview(
      String auth,
      String accept,
      String owner,
      String repo,
      int pullNumber,
      CreateReviewRequest request) {
    return GitHubLostWrites.SHARED.carrying(
        new GitHubLostWrites.Target(owner, repo, pullNumber),
        notice ->
            GitHubWriteRetry.DEFAULT.call(
                "a review on " + owner + "/" + repo + " #" + pullNumber,
                auth,
                credential ->
                    createReviewOnce(
                        credential,
                        accept,
                        owner,
                        repo,
                        pullNumber,
                        new CreateReviewRequest(
                            request.commitId(),
                            GitHubLostWrites.prepend(notice, request.body()),
                            request.event(),
                            request.comments()))));
  }

  // GitHub serves 30 reviews per page by default; request the 100 max and bound the page walk.
  int REVIEWS_PER_PAGE = 100;
  int MAX_REVIEW_PAGES = 10;

  @GET
  @Path("/repos/{owner}/{repo}/pulls/{pullNumber}/reviews")
  @Produces(MediaType.APPLICATION_JSON)
  List<ReviewResponse> listReviewsPageOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("pullNumber") int pullNumber,
      @QueryParam("per_page") int perPage,
      @QueryParam("page") int page);

  /** One page of a PR's reviews, healing a rejected credential per page (#626). */
  default List<ReviewResponse> listReviewsPage(
      String auth,
      String accept,
      String owner,
      String repo,
      int pullNumber,
      int perPage,
      int page) {
    return GitHubIdempotentRetry.DEFAULT.retrying(
        "reviews page " + page + " of " + owner + "/" + repo + "#" + pullNumber,
        auth,
        credential ->
            listReviewsPageOnce(credential, accept, owner, repo, pullNumber, perPage, page));
  }

  /**
   * One HTTP attempt at the headers of a PR's review listing: the listing's own route, asked for
   * with {@code HEAD} so that no page is read for its header. Nothing here relies on GitHub
   * answering it: a status other than 200 and an answer without a {@code Link} header both leave
   * the last page unknown, and the listing then walks forward ({@link #listReviews}).
   */
  @HEAD
  @Path("/repos/{owner}/{repo}/pulls/{pullNumber}/reviews")
  Response lastReviewPageOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("pullNumber") int pullNumber,
      @QueryParam("per_page") int perPage);

  /**
   * What stands between the quotes of a quoted parameter value: any character but a quote or a
   * backslash, or a backslash with the character it escapes.
   */
  String QUOTED_TEXT = "(?:[^\"\\\\]|\\\\.)*+";

  /**
   * One link of a {@code Link} header: its address, then its parameters up to the comma that ends
   * the link. A comma or an angle bracket inside a quoted value is part of that value. Each link
   * must start where the one before it ended, so a header that cannot be read as links to that
   * point gives no more of them.
   */
  Pattern LINK =
      Pattern.compile("\\G[\\s,]*+<([^<>]*+)>((?:[^\",]|\"" + QUOTED_TEXT + "\")*+)(?=,|$)");

  /** The value of a link parameter after its name: quoted, or a bare token. */
  String LINK_PARAMETER_VALUE = "=\\s*+(?:\"(" + QUOTED_TEXT + ")\"|([^\\s;,\"]*+))";

  /**
   * One parameter of a link: its name, then its value when it has one. Each parameter must start
   * where the one before it ended, so text inside another parameter's value is never read as a
   * parameter of its own.
   */
  Pattern LINK_PARAMETER =
      Pattern.compile("\\G\\s*+;\\s*+([^\\s=;,\"]++)\\s*+(?:" + LINK_PARAMETER_VALUE + ")?+");

  /** The {@code page} parameter of a link's address, wherever it stands in the query. */
  Pattern PAGE_PARAMETER = Pattern.compile("[?&]page=(\\d{1,7})(?:[&#]|$)");

  /** What {@link #lastReviewPage} answers when the header does not say which page is last. */
  int LAST_PAGE_UNKNOWN = 0;

  /**
   * How many pages past the first {@value #MAX_REVIEW_PAGES} {@link #listReviews} walks forward
   * when the last page is not known.
   */
  int MAX_UNGUIDED_REVIEW_PAGES = 50;

  /**
   * The page number of the link whose relations include {@code last} in a {@code Link} header, or
   * {@link #LAST_PAGE_UNKNOWN} when the header is absent, has no such link or gives it no readable
   * {@code page}. The links may come in any order, the relation list may hold more than one
   * relation, and {@code page} may stand anywhere in the query. Only a link's own {@code rel}
   * parameter gives its relations, the first one when there are several: the same text inside
   * another parameter's value does not. A header that cannot be read up to that link leaves the
   * last page unknown.
   */
  static int lastPage(String linkHeader) {
    var links = LINK.matcher(linkHeader != null ? linkHeader : "");
    while (links.find()) {
      if (namesLast(relations(links.group(2)))) {
        var page = PAGE_PARAMETER.matcher(links.group(1));
        return page.find() ? Integer.parseInt(page.group(1)) : LAST_PAGE_UNKNOWN;
      }
    }
    return LAST_PAGE_UNKNOWN;
  }

  /** The value of the first {@code rel} among a link's parameters; empty when it has none. */
  private static String relations(String parameters) {
    var parameter = LINK_PARAMETER.matcher(parameters);
    while (parameter.find()) {
      if ("rel".equalsIgnoreCase(parameter.group(1))) {
        var quoted = parameter.group(2);
        var bare = parameter.group(3);
        if (quoted != null) {
          return quoted;
        }
        return bare != null ? bare : "";
      }
    }
    return "";
  }

  private static boolean namesLast(String relations) {
    for (var relation : relations.trim().split("\\s+")) {
      if ("last".equalsIgnoreCase(relation)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The number of the last page of a PR's reviews at {@value #REVIEWS_PER_PAGE} a page, from the
   * {@code Link} header GitHub answers the listing with ({@link #lastPage}); {@link
   * #LAST_PAGE_UNKNOWN} when the header does not say. Only the page number is taken from the
   * header, never an address.
   */
  default int lastReviewPage(
      String auth, String accept, String owner, String repo, int pullNumber) {
    // A hint the listing walks on without (#1799): a gateway failure is not waited out here.
    return GitHubTokenRefresh.SHARED.retrying(
        "last reviews page of " + owner + "/" + repo + "#" + pullNumber,
        auth,
        credential -> {
          try (var response =
              lastReviewPageOnce(credential, accept, owner, repo, pullNumber, REVIEWS_PER_PAGE)) {
            if (response.getStatus() != 200) {
              throw new WebApplicationException(response.getStatus());
            }
            return lastPage(response.getHeaderString("Link"));
          }
        });
  }

  /**
   * Lists a PR's reviews, oldest first, walking pages of {@value #REVIEWS_PER_PAGE} so a long-lived
   * PR's reviews are not silently truncated. A single-page fetch caps at GitHub's 30-per-page
   * default, which would hide a prior bot review (skewing first-review detection and the backstop)
   * and leave a pending bot review past page one undismissed. A first page that is not full is the
   * whole listing and costs that one call.
   *
   * <p>At most {@value #MAX_REVIEW_PAGES} pages' worth is returned. GitHub lists oldest first and
   * every inline reply adds a review, so anyone can push a PR past that many. When the first page
   * is full, the number of the last page is read ({@link #lastReviewPage}) and the walk goes on
   * from the first page it will keep: the second, or, on a listing longer than is kept, one near
   * the end, so what is returned is the newest reviews, not the oldest, and no page is read to be
   * thrown away. The bot's latest verdict is among those. A result of exactly that size means older
   * reviews may have been left out, an approval or a pending review of the bot's among them; {@code
   * ReviewListing} reads those apart.
   *
   * <p>The header is a hint, and the pages decide. A listing ends at a page that is not full, so
   * every page before the one the header names must be full and that one must not be. When a page
   * before it is not full, the header named a page past the end: the walk starts over from the
   * second page and goes forward. When the page it names is full, there may be more: the walk goes
   * on forward from there. Either way a result shorter than the limit is returned only when the
   * pages from the first to a page that is not full were all read, never because the header said
   * so.
   *
   * <p>The calls are bounded. With a header that is right, a listing costs the first page, the
   * header read and at most {@value #MAX_REVIEW_PAGES} + 2 pages more (one more than is kept,
   * because the last page is rarely full, and one after a last page that is full): 14 calls,
   * however long the listing is. With a header that is wrong, the forward walk is added: at most
   * {@value #MAX_REVIEW_PAGES} + {@value #MAX_UNGUIDED_REVIEW_PAGES} pages more.
   *
   * <p>When the header does not say which page is last, the walk does not stop at the oldest
   * reviews: it goes on page by page to the first short one, up to page {@value #MAX_REVIEW_PAGES}
   * + {@value #MAX_UNGUIDED_REVIEW_PAGES} (60 page reads and the header read at most), and the
   * newest reviews it reached are returned. A forward walk that reaches its last page without
   * meeting one that is not full says so at warn; its result is of the full size, so a caller that
   * reads the bot's own reviews apart at that size ({@code ReviewListing}) still does. A header
   * read that fails or is refused is taken the same way, so the listing does not fail with it.
   *
   * <p>A page that does not come fails the listing with a {@link ProcessingException}, on every
   * path: the first page, the walk the header guides and the forward walk. Reading on would leave a
   * hole in a result of the full size, which nothing could tell from a whole one, and stopping
   * there would return fewer reviews than that size, which a caller takes for every review there
   * is. A pull request with no reviews answers an empty page, which is not this.
   */
  default List<ReviewResponse> listReviews(
      String auth, String accept, String owner, String repo, int pullNumber) {
    var pull = new ReviewPages(this, auth, accept, owner, repo, pullNumber);
    var first = new ArrayList<ReviewResponse>();
    if (!addedAFullPage(first, pull.page(1))) {
      return first;
    }
    int last = lastReviewPageOrUnknown(this, auth, accept, owner, repo, pullNumber);
    // The first page is full, so a header that names it as the last is as good as none.
    Optional<List<ReviewResponse>> guided =
        last < 2 ? Optional.empty() : guidedWalk(pull, first, last);
    var listed =
        guided.orElseGet(
            () -> forwardWalk(pull, first, 2, MAX_REVIEW_PAGES + MAX_UNGUIDED_REVIEW_PAGES));
    int kept = MAX_REVIEW_PAGES * REVIEWS_PER_PAGE;
    return new ArrayList<>(listed.subList(Math.max(0, listed.size() - kept), listed.size()));
  }

  /** The pull request whose review pages a listing reads, with the credential to read them. */
  final class ReviewPages {
    private final GitHubReviewClient client;
    private final String auth;
    private final String accept;
    private final String owner;
    private final String repo;
    private final int pr;

    ReviewPages(
        GitHubReviewClient client, String auth, String accept, String owner, String repo, int pr) {
      this.client = client;
      this.auth = auth;
      this.accept = accept;
      this.owner = owner;
      this.repo = repo;
      this.pr = pr;
    }

    String owner() {
      return owner;
    }

    String repo() {
      return repo;
    }

    int pr() {
      return pr;
    }

    /** The page as the client returned it: {@code null} when it did not come. */
    List<ReviewResponse> pageOrNull(int page) {
      return client.listReviewsPage(auth, accept, owner, repo, pr, REVIEWS_PER_PAGE, page);
    }

    /**
     * The page, or a {@link ProcessingException} when it did not come. A page that did not come is
     * a read that failed, never the end of the listing: taking it for the end would return a short
     * listing that a caller takes for every review there is.
     */
    List<ReviewResponse> page(int page) {
      var batch = pageOrNull(page);
      if (batch == null) {
        throw new ProcessingException(
            "Reviews page %d of %s/%s#%d did not come".formatted(page, owner, repo, pr));
      }
      return batch;
    }
  }

  /**
   * The walk the header guides: the pages that are kept, up to the page it names as last. Empty
   * when a page before that one is not full and the pages before the walk's first one were not
   * read, so the caller walks forward from the start; the reviews read are of no use then, since
   * nothing says where the listing ends.
   */
  private static Optional<List<ReviewResponse>> guidedWalk(
      ReviewPages pull, List<ReviewResponse> first, int last) {
    // One page more than is kept, because the last page is rarely full.
    int from = Math.max(2, last - MAX_REVIEW_PAGES);
    // From a later page on, the first page stops short of the ones at the end and is not kept.
    var all = new ArrayList<ReviewResponse>(from == 2 ? first : List.of());
    for (int page = from; page <= last; page++) {
      var batch = pull.pageOrNull(page);
      if (batch == null) {
        // The pages after it would be read past a hole, and the result would look complete.
        throw new ProcessingException(
            "Reviews page %d of %d of %s/%s#%d did not come"
                .formatted(page, last, pull.owner(), pull.repo(), pull.pr()));
      }
      boolean full = addedAFullPage(all, batch);
      if (!full && page < last) {
        warnOfWrongHeader(pull, last, "page " + page + " is not full");
        // Read from the first page on, the listing ends here. Otherwise its end is not known.
        return from == 2 ? Optional.of(all) : Optional.empty();
      }
      if (full && page == last) {
        return Optional.of(pastAFullLastPage(pull, all, last));
      }
    }
    return Optional.of(all);
  }

  /**
   * {@code read}, which ends with the full page the header names as last ({@code last}), followed
   * by any reviews after it. A last page that is full may be the end all the same: only a review
   * after it shows that the header named a page before the end, which is logged at warn.
   */
  private static List<ReviewResponse> pastAFullLastPage(
      ReviewPages pull, List<ReviewResponse> read, int last) {
    var further = forwardWalk(pull, read, last + 1, last + MAX_UNGUIDED_REVIEW_PAGES);
    if (further.size() > read.size()) {
      warnOfWrongHeader(pull, last, "reviews follow that page");
    }
    return further;
  }

  /**
   * {@code read}, followed by the pages from {@code from} up to the first that is not full, {@code
   * end} at most. A page that does not come fails the walk ({@link ReviewPages#page}). Reaching
   * {@code end} with every page full is logged at warn: the newest reviews may lie past it.
   */
  private static List<ReviewResponse> forwardWalk(
      ReviewPages pull, List<ReviewResponse> read, int from, int end) {
    var all = new ArrayList<ReviewResponse>(read);
    for (int page = from; page <= end; page++) {
      if (!addedAFullPage(all, pull.page(page))) {
        return all;
      }
    }
    LoggerFactory.getLogger(GitHubReviewClient.class)
        .warn(
            "Reviews of {}/{}#{} were walked to page {} without reaching the end: the newest"
                + " reviews read are returned, and newer ones may not have been read",
            pull.owner(),
            pull.repo(),
            pull.pr(),
            end);
    return all;
  }

  private static void warnOfWrongHeader(ReviewPages pull, int last, String found) {
    LoggerFactory.getLogger(GitHubReviewClient.class)
        .warn(
            "The Link header named page {} as the last reviews page of {}/{}#{}, but {}; walking"
                + " the pages forward",
            last,
            pull.owner(),
            pull.repo(),
            pull.pr(),
            found);
  }

  /** Adds {@code batch} and says whether it was a full page. */
  private static boolean addedAFullPage(List<ReviewResponse> all, List<ReviewResponse> batch) {
    all.addAll(batch);
    return batch.size() == REVIEWS_PER_PAGE;
  }

  /**
   * {@link #lastReviewPage}, or {@link #LAST_PAGE_UNKNOWN} when that read fails. The forward walk
   * reaches the newest reviews without the header: a failed read of it costs page reads, not the
   * listing.
   */
  private static int lastReviewPageOrUnknown(
      GitHubReviewClient client, String auth, String accept, String owner, String repo, int pr) {
    try {
      return client.lastReviewPage(auth, accept, owner, repo, pr);
    } catch (WebApplicationException | ProcessingException e) {
      LoggerFactory.getLogger(GitHubReviewClient.class)
          .warn(
              "Could not read the last reviews page of {}/{}#{}; walking the pages forward: {}",
              owner,
              repo,
              pr,
              e.getMessage());
      return LAST_PAGE_UNKNOWN;
    }
  }

  // GitHub serves 30 inline comments per page by default; request the 100 max and bound the walk.
  int COMMENTS_PER_PAGE = 100;
  int MAX_COMMENT_PAGES = 10;

  @GET
  @Path("/repos/{owner}/{repo}/pulls/{pullNumber}/comments")
  @Produces(MediaType.APPLICATION_JSON)
  List<PullRequestComment> listPullRequestCommentsPageOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("pullNumber") int pullNumber,
      @QueryParam("per_page") int perPage,
      @QueryParam("page") int page);

  /** One page of a PR's inline comments, healing a rejected credential per page (#626). */
  default List<PullRequestComment> listPullRequestCommentsPage(
      String auth,
      String accept,
      String owner,
      String repo,
      int pullNumber,
      int perPage,
      int page) {
    return GitHubIdempotentRetry.DEFAULT.retrying(
        "inline comments page " + page + " of " + owner + "/" + repo + "#" + pullNumber,
        auth,
        credential ->
            listPullRequestCommentsPageOnce(
                credential, accept, owner, repo, pullNumber, perPage, page));
  }

  @GET
  @Path("/repos/{owner}/{repo}/pulls/comments/{commentId}")
  @Produces(MediaType.APPLICATION_JSON)
  PullRequestComment getPullRequestCommentOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("commentId") long commentId);

  /** Reads one inline comment, healing a rejected credential once (#626). */
  default PullRequestComment getPullRequestComment(
      String auth, String accept, String owner, String repo, long commentId) {
    return GitHubIdempotentRetry.DEFAULT.retrying(
        "inline comment " + commentId + " on " + owner + "/" + repo,
        auth,
        credential -> getPullRequestCommentOnce(credential, accept, owner, repo, commentId));
  }

  /**
   * Lists a PR's inline review comments, walking pages of {@value #COMMENTS_PER_PAGE} up to {@value
   * #MAX_COMMENT_PAGES} pages so a busy PR's threads are not silently truncated. A single-page
   * fetch caps at GitHub's 30-per-page default and drops everything past page one, which would make
   * follow-up dedup re-raise replied findings and leave addressed threads unresolved. Stops at the
   * first short/empty page.
   */
  default List<PullRequestComment> listPullRequestComments(
      String auth, String accept, String owner, String repo, int pullNumber) {
    var all = new ArrayList<PullRequestComment>();
    List<PullRequestComment> batch;
    int page = 1;
    do {
      batch =
          listPullRequestCommentsPage(
              auth, accept, owner, repo, pullNumber, COMMENTS_PER_PAGE, page);
      if (batch != null) {
        all.addAll(batch);
      }
      page++;
    } while (batch != null && batch.size() == COMMENTS_PER_PAGE && page <= MAX_COMMENT_PAGES);
    return all;
  }

  /**
   * One HTTP attempt at an inline comment. Callers want {@link #createPullRequestComment} instead.
   */
  @POST
  @Path("/repos/{owner}/{repo}/pulls/{pullNumber}/comments")
  @Produces(MediaType.APPLICATION_JSON)
  @Consumes(MediaType.APPLICATION_JSON)
  PullRequestCommentResponse createPullRequestCommentOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("pullNumber") int pullNumber,
      CreatePullRequestCommentRequest request);

  /**
   * Posts an inline comment, with the throttle backoff described on {@link GitHubWriteRetry}. An
   * inline comment is anchored to a diff line, so it is a poor place to announce an unrelated
   * dropped post and does not carry a notice — but losing one is still a loss the pull request
   * should hear about, so it leaves a notice for the next comment to carry (#578).
   *
   * <p>A caller with more than one route to the same piece of content wraps them in {@link
   * #asOneComment}, which is what keeps a comment a later route delivered from being announced as
   * lost (#729).
   */
  default PullRequestCommentResponse createPullRequestComment(
      String auth,
      String accept,
      String owner,
      String repo,
      int pullNumber,
      CreatePullRequestCommentRequest request) {
    return GitHubLostWrites.SHARED.recording(
        new GitHubLostWrites.Target(owner, repo, pullNumber),
        () ->
            GitHubWriteRetry.DEFAULT.call(
                "an inline comment on " + owner + "/" + repo + " #" + pullNumber,
                auth,
                credential ->
                    createPullRequestCommentOnce(
                        credential, accept, owner, repo, pullNumber, request)));
  }

  /**
   * Runs {@code routes} — several content-creating calls that are alternative ways of getting the
   * <em>same</em> content onto the pull request — as one delivery, so a throttle that costs one
   * route its turn is only announced to the pull request if no route delivered the content at all
   * (#729).
   *
   * <p>Without this the accounting counts refused HTTP calls rather than lost content: #721's
   * file-level fallback lands the finding and the review body published moments later still leads
   * with "an earlier reply on this pull request was never posted … run the command again", twice
   * over for a finding whose suggestion block earned the line-anchored route a second attempt.
   *
   * <p>The routes need not all be {@link #createPullRequestComment}: #704's fallback carries a
   * refused review body over to {@link GitHubCommentClient#createComment}, and those two are one
   * delivery for the same reason (#748). What has to match is the pull request they aim at — a
   * group speaks for one pull request only.
   *
   * <p>Lives here rather than at the call site because the notice registry is this package's, and
   * {@link #createPullRequestComment} on this interface is the call it was built for.
   */
  static <T> T asOneComment(String owner, String repo, int pullNumber, Supplier<T> routes) {
    return GitHubLostWrites.SHARED.asOneDelivery(
        new GitHubLostWrites.Target(owner, repo, pullNumber), routes);
  }

  /** One HTTP attempt at a thread reply. Callers want {@link #replyToReviewComment} instead. */
  @POST
  @Path("/repos/{owner}/{repo}/pulls/{pullNumber}/comments/{commentId}/replies")
  @Produces(MediaType.APPLICATION_JSON)
  @Consumes(MediaType.APPLICATION_JSON)
  PullRequestCommentResponse replyToReviewCommentOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("pullNumber") int pullNumber,
      @PathParam("commentId") long commentId,
      ReplyToReviewCommentRequest request);

  /**
   * Replies in a review thread, with the throttle backoff described on {@link GitHubWriteRetry}.
   * Like an inline comment it belongs to its thread rather than to the conversation, so it leaves a
   * dropped-post notice behind (#578) without carrying one.
   */
  default PullRequestCommentResponse replyToReviewComment(
      String auth,
      String accept,
      String owner,
      String repo,
      int pullNumber,
      long commentId,
      ReplyToReviewCommentRequest request) {
    return GitHubLostWrites.SHARED.recording(
        new GitHubLostWrites.Target(owner, repo, pullNumber),
        () ->
            GitHubWriteRetry.DEFAULT.call(
                "a reply to comment " + commentId + " on " + owner + "/" + repo + " #" + pullNumber,
                auth,
                credential ->
                    replyToReviewCommentOnce(
                        credential, accept, owner, repo, pullNumber, commentId, request)));
  }

  /**
   * One HTTP attempt at deleting a pending review. Callers want {@link #deletePendingReview}
   * instead.
   */
  @DELETE
  @Path("/repos/{owner}/{repo}/pulls/{pullNumber}/reviews/{reviewId}")
  void deletePendingReviewOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("pullNumber") int pullNumber,
      @PathParam("reviewId") long reviewId);

  /**
   * Deletes a pending pull request review, with the throttle backoff described on {@link
   * GitHubWriteRetry}.
   */
  default void deletePendingReview(
      String auth, String accept, String owner, String repo, int pullNumber, long reviewId) {
    GitHubWriteRetry.DEFAULT.call(
        "delete pending review " + reviewId + " on " + owner + "/" + repo + " #" + pullNumber,
        auth,
        credential -> {
          deletePendingReviewOnce(credential, accept, owner, repo, pullNumber, reviewId);
          return null;
        });
  }

  /**
   * One HTTP attempt at deleting a review comment. Callers want {@link #deletePullRequestComment}
   * instead.
   */
  @DELETE
  @Path("/repos/{owner}/{repo}/pulls/comments/{commentId}")
  void deletePullRequestCommentOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("commentId") long commentId);

  /**
   * Deletes a pull request review comment, with the throttle backoff described on {@link
   * GitHubWriteRetry}. {@code pullNumber} only names the pull request in the log; the route takes
   * the comment id alone.
   */
  default void deletePullRequestComment(
      String auth, String accept, String owner, String repo, int pullNumber, long commentId) {
    GitHubWriteRetry.DEFAULT.call(
        "delete comment " + commentId + " on " + owner + "/" + repo + " #" + pullNumber,
        auth,
        credential -> {
          deletePullRequestCommentOnce(credential, accept, owner, repo, commentId);
          return null;
        });
  }

  /** One HTTP attempt at dismissing a review. Callers want {@link #dismissReview} instead. */
  @PUT
  @Path("/repos/{owner}/{repo}/pulls/{pullNumber}/reviews/{reviewId}/dismissals")
  @Produces(MediaType.APPLICATION_JSON)
  @Consumes(MediaType.APPLICATION_JSON)
  ReviewResponse dismissReviewOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("pullNumber") int pullNumber,
      @PathParam("reviewId") long reviewId,
      DismissReviewRequest request);

  /**
   * Dismisses a submitted review, with the throttle backoff described on {@link GitHubWriteRetry}.
   * GitHub keeps the review and its comments and marks it {@code DISMISSED}, so it no longer counts
   * towards the pull request's approvals. The route needs the App's "Pull requests: write"
   * permission. GitHub's reference adds that on a protected branch the caller must be a repository
   * administrator or on the rule's list of people, teams and apps that may dismiss reviews.
   */
  default ReviewResponse dismissReview(
      String auth,
      String accept,
      String owner,
      String repo,
      int pullNumber,
      long reviewId,
      String message) {
    return GitHubWriteRetry.DEFAULT.call(
        "dismiss review " + reviewId + " on " + owner + "/" + repo + " #" + pullNumber,
        auth,
        credential ->
            dismissReviewOnce(
                credential,
                accept,
                owner,
                repo,
                pullNumber,
                reviewId,
                new DismissReviewRequest(message, DISMISS_EVENT)));
  }

  /** One HTTP attempt at reading one review. Callers want {@link #getReview} instead. */
  @GET
  @Path("/repos/{owner}/{repo}/pulls/{pullNumber}/reviews/{reviewId}")
  @Produces(MediaType.APPLICATION_JSON)
  ReviewResponse getReviewOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("pullNumber") int pullNumber,
      @PathParam("reviewId") long reviewId);

  /** Reads one review, healing a rejected credential once (#626). */
  default ReviewResponse getReview(
      String auth, String accept, String owner, String repo, int pullNumber, long reviewId) {
    return GitHubIdempotentRetry.DEFAULT.retrying(
        "review " + reviewId + " on " + owner + "/" + repo + "#" + pullNumber,
        auth,
        credential -> getReviewOnce(credential, accept, owner, repo, pullNumber, reviewId));
  }

  /**
   * One HTTP attempt at submitting a pending review. Callers want {@link #submitReview} instead.
   * GitHub's REST reference documents this route as {@code POST
   * /repos/{owner}/{repo}/pulls/{pull_number}/reviews/{review_id}/events} ("Submit a review for a
   * pull request"); {@code PUT} on {@code …/reviews/{review_id}} updates a review, it does not
   * submit one.
   */
  @POST
  @Path("/repos/{owner}/{repo}/pulls/{pullNumber}/reviews/{reviewId}/events")
  @Produces(MediaType.APPLICATION_JSON)
  @Consumes(MediaType.APPLICATION_JSON)
  ReviewResponse submitReviewOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("pullNumber") int pullNumber,
      @PathParam("reviewId") long reviewId,
      SubmitReviewRequest request);

  /**
   * Submits a pending pull request review, with the throttle backoff described on {@link
   * GitHubWriteRetry}.
   */
  default ReviewResponse submitReview(
      String auth,
      String accept,
      String owner,
      String repo,
      int pullNumber,
      long reviewId,
      SubmitReviewRequest request) {
    return GitHubLostWrites.SHARED.carrying(
        new GitHubLostWrites.Target(owner, repo, pullNumber),
        notice ->
            GitHubWriteRetry.DEFAULT.call(
                "submit review " + reviewId + " on " + owner + "/" + repo + " #" + pullNumber,
                auth,
                credential ->
                    submitReviewOnce(
                        credential,
                        accept,
                        owner,
                        repo,
                        pullNumber,
                        reviewId,
                        new SubmitReviewRequest(
                            GitHubLostWrites.prepend(notice, request.body()), request.event()))));
  }

  /**
   * Creates a review left in {@code PENDING} state so inline threads can attach before it is
   * submitted (#1434). The response's {@code node_id} is what {@code
   * ReviewThreadService#addPendingReviewThread} attaches each thread to.
   */
  default ReviewResponse createPendingReview(
      String auth, String accept, String owner, String repo, int pullNumber, String commitId) {
    return createReview(
        auth,
        accept,
        owner,
        repo,
        pullNumber,
        new CreateReviewRequest(commitId, "", null, List.of()));
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record CreateReviewRequest(
      @JsonProperty("commit_id") String commitId,
      String body,
      String event, // APPROVE, REQUEST_CHANGES, COMMENT; null leaves the review PENDING
      List<ReviewComment> comments) {
    public CreateReviewRequest {
      body = CommentBodyLimit.cap(body);
      comments = comments == null ? List.of() : List.copyOf(comments);
    }
  }

  record ReviewComment(
      String path,
      Integer line,
      @JsonProperty("start_line") Integer startLine,
      @JsonProperty("start_side") String startSide,
      String side,
      String body) {}

  /**
   * A pull request review comment. When {@code startLine} is set, the comment spans the inclusive
   * range {@code start_line}..{@code line} so a GitHub suggestion replaces every line in it; a
   * single-line comment leaves both range fields null and they are omitted from the payload.
   *
   * <p>{@code subjectType} selects what the thread hangs off. It is null — and omitted — for the
   * line-anchored comments that are the normal case, and {@value #SUBJECT_TYPE_FILE} for a thread
   * filed on the file as a whole (#712). GitHub rejects a file-level request that also carries a
   * position, so {@code line}, {@code side} and both range fields are nullable and left out
   * together; the {@code NON_NULL} inclusion above is what keeps them off that payload.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  record CreatePullRequestCommentRequest(
      @JsonProperty("commit_id") String commitId,
      String body,
      String path,
      Integer line,
      String side,
      @JsonProperty("start_line") Integer startLine,
      @JsonProperty("start_side") String startSide,
      @JsonProperty("subject_type") String subjectType) {
    public CreatePullRequestCommentRequest {
      body = CommentBodyLimit.cap(body);
    }

    /** The line-anchored shape, which names no subject type — GitHub defaults it to the line. */
    public CreatePullRequestCommentRequest(
        String commitId,
        String body,
        String path,
        Integer line,
        String side,
        Integer startLine,
        String startSide) {
      this(commitId, body, path, line, side, startLine, startSide, null);
    }

    /** A thread on the file as a whole: no line, no side, no range — only the path. */
    public static CreatePullRequestCommentRequest onFile(
        String commitId, String body, String path) {
      return new CreatePullRequestCommentRequest(
          commitId, body, path, null, null, null, null, SUBJECT_TYPE_FILE);
    }

    /** Whether this is a thread on the file as a whole rather than on a line. */
    public boolean fileLevel() {
      return SUBJECT_TYPE_FILE.equals(subjectType);
    }
  }

  /**
   * Payload for {@link #submitReviewOnce}: the body and one of APPROVE, REQUEST_CHANGES, COMMENT.
   */
  record SubmitReviewRequest(String body, String event) {
    public SubmitReviewRequest {
      body = CommentBodyLimit.cap(body);
    }
  }

  /** The one {@code event} GitHub accepts on the dismissal route. */
  String DISMISS_EVENT = "DISMISS";

  /** Payload for {@link #dismissReviewOnce}: the reason shown on the pull request's timeline. */
  record DismissReviewRequest(String message, String event) {}

  /** GitHub's {@code subject_type} for a review thread that targets a whole file. */
  String SUBJECT_TYPE_FILE = "file";

  /** Reply posted into an existing review thread, keyed by the thread's root comment id in path. */
  record ReplyToReviewCommentRequest(String body) {
    public ReplyToReviewCommentRequest {
      body = CommentBodyLimit.cap(body);
    }
  }

  record PullRequestCommentResponse(long id, String body, String path, Integer line) {}

  /**
   * An inline review comment; replies carry the root comment's id in {@code inReplyToId}.
   *
   * <p>{@code authorAssociation} is GitHub's per-comment statement of the author's relationship to
   * the repository ({@code OWNER}/{@code MEMBER}/{@code COLLABORATOR}/{@code CONTRIBUTOR}/{@code
   * NONE}/…). The follow-up analyzer uses it as the first check that tells a maintainer's reply,
   * which may clear an approve hold or overrule a finding, from a fork-PR author's, which may not.
   * It grants nothing by itself: the author's write access must also be confirmed with GitHub.
   *
   * <p>{@code line} and {@code originalLine} are the comment's line on the current and on the
   * original diff ({@code null} when GitHub gives none, as for a file-level comment or an outdated
   * line). The in-thread clear directive compares a {@code path:line} it names against them
   * (#1066).
   *
   * <p>{@code createdAt} is when GitHub says the comment was posted. It tells a thread opened
   * before a round closed its finding from one opened since (#1437); {@code null} orders nothing. A
   * comment attached to a pending review has the time it was attached, and nobody else can see it
   * until that review, {@code pullRequestReviewId}, is submitted (#1897).
   */
  record PullRequestComment(
      long id,
      @JsonProperty("in_reply_to_id") Long inReplyToId,
      String path,
      String body,
      ReviewResponse.User user,
      @JsonProperty("author_association") String authorAssociation,
      Integer line,
      @JsonProperty("original_line") Integer originalLine,
      // The commit the comment was posted on (#1319); null when GitHub gives none.
      @JsonProperty("original_commit_id") String originalCommitId,
      // When it was posted, as ISO 8601 (#1879); null when GitHub gives none.
      @JsonProperty("created_at") String createdAt,
      // The review it belongs to (#1897): GitHub wraps a comment posted alone in one of its own.
      @JsonProperty("pull_request_review_id") Long pullRequestReviewId) {

    /** The text comes in with its runs of combining marks cut ({@link CombiningMarks}). */
    public PullRequestComment {
      body = CombiningMarks.bounded(body);
    }

    /**
     * Starts a comment with the id GitHub gave it and nothing else known: a thread's root comment
     * ({@code inReplyToId} unset), with no path, no text, no author, no author association, no line
     * on either diff, no original commit, no creation time and no review. The path and the text are
     * adjacent strings, and the two lines adjacent {@code Integer}s, so each is set by name. A
     * comment with no author association is read as not write-capable, the safe direction: it must
     * not clear a hold or overrule a finding. The component names are GitHub's field names.
     */
    public static Builder builder(long id) {
      return new Builder(id);
    }

    /**
     * A builder holding every component of this comment, for a copy that changes some of them. A
     * component added to the record must be added here too, or a copy carries its default.
     */
    public Builder toBuilder() {
      return new Builder(id)
          .inReplyToId(inReplyToId)
          .path(path)
          .body(body)
          .user(user)
          .authorAssociation(authorAssociation)
          .line(line)
          .originalLine(originalLine)
          .originalCommitId(originalCommitId)
          .createdAt(createdAt)
          .pullRequestReviewId(pullRequestReviewId);
    }

    /**
     * Builds a {@link PullRequestComment} by component name; see {@link
     * PullRequestComment#builder}.
     */
    public static final class Builder {
      private final long id;
      private Long inReplyToId;
      private String path;
      private String body;
      private ReviewResponse.User user;
      private String authorAssociation;
      private Integer line;
      private Integer originalLine;
      private String originalCommitId;
      private String createdAt;
      private Long pullRequestReviewId;

      private Builder(long id) {
        this.id = id;
      }

      /** The id of the thread's root comment, for a reply; unset for the root itself. */
      public Builder inReplyToId(Long inReplyToId) {
        this.inReplyToId = inReplyToId;
        return this;
      }

      public Builder path(String path) {
        this.path = path;
        return this;
      }

      public Builder body(String body) {
        this.body = body;
        return this;
      }

      public Builder user(ReviewResponse.User user) {
        this.user = user;
        return this;
      }

      /** GitHub's word for the author's relationship to the repository, such as {@code MEMBER}. */
      public Builder authorAssociation(String authorAssociation) {
        this.authorAssociation = authorAssociation;
        return this;
      }

      /** The comment's line on the current diff. */
      public Builder line(Integer line) {
        this.line = line;
        return this;
      }

      /** The comment's line on the original diff. */
      public Builder originalLine(Integer originalLine) {
        this.originalLine = originalLine;
        return this;
      }

      /** The commit the comment was posted on (#1319). */
      public Builder originalCommitId(String originalCommitId) {
        this.originalCommitId = originalCommitId;
        return this;
      }

      /** When the comment was posted, as ISO 8601. */
      public Builder createdAt(String createdAt) {
        this.createdAt = createdAt;
        return this;
      }

      /** The id of the review the comment belongs to. */
      public Builder pullRequestReviewId(Long pullRequestReviewId) {
        this.pullRequestReviewId = pullRequestReviewId;
        return this;
      }

      public PullRequestComment build() {
        return new PullRequestComment(
            id,
            inReplyToId,
            path,
            body,
            user,
            authorAssociation,
            line,
            originalLine,
            originalCommitId,
            createdAt,
            pullRequestReviewId);
      }
    }
  }

  /**
   * A pull request review. {@code nodeId} is the review's GraphQL node id, which the batched path
   * hands to {@code addPullRequestReviewThread} to attach a thread to a pending review (#1434).
   */
  record ReviewResponse(
      long id,
      String body,
      String state, // PENDING, APPROVED, CHANGES_REQUESTED, COMMENTED, DISMISSED
      @JsonProperty("commit_id") String commitId,
      User user,
      @JsonProperty("node_id") String nodeId,
      // ISO 8601; null on a pending review and on one read through GraphQL (ReviewListing).
      @JsonProperty("submitted_at") String submittedAt) {
    public record User(String login) {}

    /** The text comes in with its runs of combining marks cut ({@link CombiningMarks}). */
    public ReviewResponse {
      body = CombiningMarks.bounded(body);
    }

    /**
     * Starts a review with the id GitHub gave it and nothing else known: no text, no state, no
     * commit, no author, no node id and no time. The text, the state and the commit are adjacent
     * strings, so each is set by name. The component names are GitHub's field names.
     */
    public static Builder builder(long id) {
      return new Builder(id);
    }

    /**
     * A builder holding every component of this review, for a copy that changes some of them. A
     * component added to the record must be added here too, or a copy carries its default.
     */
    public Builder toBuilder() {
      return new Builder(id)
          .body(body)
          .state(state)
          .commitId(commitId)
          .user(user)
          .nodeId(nodeId)
          .submittedAt(submittedAt);
    }

    /** Builds a {@link ReviewResponse} by component name; see {@link ReviewResponse#builder}. */
    public static final class Builder {
      private final long id;
      private String body;
      private String state;
      private String commitId;
      private User user;
      private String nodeId;
      private String submittedAt;

      private Builder(long id) {
        this.id = id;
      }

      public Builder body(String body) {
        this.body = body;
        return this;
      }

      /** GitHub's word for the review's state, such as {@code PENDING} or {@code APPROVED}. */
      public Builder state(String state) {
        this.state = state;
        return this;
      }

      public Builder commitId(String commitId) {
        this.commitId = commitId;
        return this;
      }

      public Builder user(User user) {
        this.user = user;
        return this;
      }

      /** The review's GraphQL node id (#1434). */
      public Builder nodeId(String nodeId) {
        this.nodeId = nodeId;
        return this;
      }

      /** When GitHub took the review, as ISO 8601. */
      public Builder submittedAt(String submittedAt) {
        this.submittedAt = submittedAt;
        return this;
      }

      public ReviewResponse build() {
        return new ReviewResponse(id, body, state, commitId, user, nodeId, submittedAt);
      }
    }
  }
}
