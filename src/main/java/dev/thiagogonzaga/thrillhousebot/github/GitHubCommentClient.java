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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

@RegisterRestClient(configKey = "github-api")
@RegisterProvider(GitHubErrorLogger.class)
@RegisterProvider(GitHubRestClientOptions.class)
public interface GitHubCommentClient {

  /** One HTTP attempt at creating a comment. Callers want {@link #createComment} instead. */
  @POST
  @Path("/repos/{owner}/{repo}/issues/{issueNumber}/comments")
  @Produces(MediaType.APPLICATION_JSON)
  @Consumes(MediaType.APPLICATION_JSON)
  CommentResponse createCommentOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("issueNumber") int issueNumber,
      CreateCommentRequest request);

  /**
   * Posts a comment, backing off and reposting while GitHub is throttling (#568). This is the last
   * step of a command that has already run its model call to completion, so a 403 from GitHub's
   * content-creation secondary rate limit used to discard a finished, paid-for generation outright
   * — 7 of 56 responses in the burst that motivated this. {@link GitHubWriteRetry} repeats the post
   * only on a positively identified throttle, never on an ambiguous failure that might already have
   * created the comment, so no reply is ever posted twice.
   *
   * <p>This is also the surface that tells the user when a post was lost anyway (#578): a comment
   * dropped once the budget is spent leaves a notice behind, and the next comment to land on the
   * same pull request carries it up front. See {@link GitHubLostWrites} for why the notice travels
   * with a comment rather than being posted as one.
   */
  default CommentResponse createComment(
      String auth,
      String accept,
      String owner,
      String repo,
      int issueNumber,
      CreateCommentRequest request) {
    return GitHubLostWrites.SHARED.carrying(
        new GitHubLostWrites.Target(owner, repo, issueNumber),
        notice ->
            GitHubWriteRetry.DEFAULT.call(
                "a comment on " + owner + "/" + repo + " #" + issueNumber,
                auth,
                credential ->
                    createCommentOnce(
                        credential,
                        accept,
                        owner,
                        repo,
                        issueNumber,
                        new CreateCommentRequest(
                            GitHubLostWrites.prepend(notice, request.body())))));
  }

  // GitHub serves 30 issue comments per page by default; 100 is the maximum.
  int COMMENTS_PER_PAGE = 100;
  int MAX_COMMENT_PAGES = 10;

  @GET
  @Path("/repos/{owner}/{repo}/issues/{issueNumber}/comments")
  @Produces(MediaType.APPLICATION_JSON)
  List<IssueComment> listCommentsPageOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("issueNumber") int issueNumber,
      @QueryParam("per_page") int perPage,
      @QueryParam("page") int page);

  /** One page of an issue's comments, healing a rejected credential per page (#626). */
  default List<IssueComment> listCommentsPage(
      String auth,
      String accept,
      String owner,
      String repo,
      int issueNumber,
      int perPage,
      int page) {
    return GitHubTokenRefresh.SHARED.retrying(
        "comments page " + page + " of " + owner + "/" + repo + "#" + issueNumber,
        auth,
        credential ->
            listCommentsPageOnce(credential, accept, owner, repo, issueNumber, perPage, page));
  }

  /**
   * Lists a PR's issue comments (the conversation thread, not the inline diff comments), oldest
   * first, walking pages of {@value #COMMENTS_PER_PAGE} up to {@value #MAX_COMMENT_PAGES} pages so
   * a busy PR's comments are not silently truncated. Used to detect a summary comment the bot
   * already posted so a re-review never duplicates it; a single-page fetch could miss the summary
   * on a busy PR and re-post it. Stops at the first short/empty page.
   */
  default List<IssueComment> listComments(
      String auth, String accept, String owner, String repo, int issueNumber) {
    var all = new ArrayList<IssueComment>();
    List<IssueComment> batch;
    int page = 1;
    do {
      batch = listCommentsPage(auth, accept, owner, repo, issueNumber, COMMENTS_PER_PAGE, page);
      if (batch != null) {
        all.addAll(batch);
      }
      page++;
    } while (batch != null && batch.size() == COMMENTS_PER_PAGE && page <= MAX_COMMENT_PAGES);
    return all;
  }

  @GET
  @Path("/repos/{owner}/{repo}/issues/{issueNumber}")
  @Produces(MediaType.APPLICATION_JSON)
  IssueDetails getIssueOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("issueNumber") int issueNumber);

  /** Reads an issue, healing a rejected credential once (#626). */
  default IssueDetails getIssue(
      String auth, String accept, String owner, String repo, int issueNumber) {
    return GitHubTokenRefresh.SHARED.retrying(
        "issue read " + owner + "/" + repo + "#" + issueNumber,
        auth,
        credential -> getIssueOnce(credential, accept, owner, repo, issueNumber));
  }

  /** One HTTP attempt at editing a comment. Callers want {@link #updateComment} instead. */
  @PATCH
  @Path("/repos/{owner}/{repo}/issues/comments/{commentId}")
  @Produces(MediaType.APPLICATION_JSON)
  @Consumes(MediaType.APPLICATION_JSON)
  CommentResponse updateCommentOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("commentId") long commentId,
      CreateCommentRequest request);

  /**
   * Edits a comment, with the same throttle backoff {@link #createComment} gets. Every follow-up
   * round edits the bot's summary comment in place with its own render (#868), so losing the edit
   * to a throttle would leave the PR showing an earlier round's summary.
   */
  default CommentResponse updateComment(
      String auth,
      String accept,
      String owner,
      String repo,
      long commentId,
      CreateCommentRequest request) {
    return GitHubWriteRetry.DEFAULT.call(
        "an edit of comment " + commentId + " on " + owner + "/" + repo,
        auth,
        credential -> updateCommentOnce(credential, accept, owner, repo, commentId, request));
  }

  record CreateCommentRequest(String body) {
    public CreateCommentRequest {
      body = CommentBodyLimit.cap(body);
    }
  }

  /**
   * Title and body of a linked issue, fetched to ground the bug-fix efficacy check and the linked
   * issue context (#58). {@code pullRequest} is GitHub's marker that the number names a pull
   * request, not an issue — the issues endpoint serves both — and is {@code null} for an issue.
   */
  record IssueDetails(
      int number,
      String title,
      String body,
      @JsonProperty("pull_request") PullRequestRef pullRequest) {

    /** The text comes in with its runs of combining marks cut ({@link CombiningMarks}). */
    public IssueDetails {
      title = CombiningMarks.bounded(title);
      body = CombiningMarks.bounded(body);
    }

    /** An issue — not a pull request — with the given title and body. */
    public IssueDetails(int number, String title, String body) {
      this(number, title, body, null);
    }

    /** Whether the number names a pull request rather than an issue. */
    public boolean isPullRequest() {
      return pullRequest != null;
    }

    /** The {@code pull_request} object the issues endpoint adds for a pull request number. */
    @RegisterForReflection
    public record PullRequestRef(String url) {}
  }

  record CommentResponse(long id, @JsonProperty("html_url") String htmlUrl) {}

  /**
   * A PR conversation comment: the id (to edit the bot's own summary in place), plus the body and
   * author needed to spot it.
   *
   * <p>{@code authorAssociation} is GitHub's per-comment statement of the author's relationship to
   * the repository ({@code OWNER}/{@code MEMBER}/{@code COLLABORATOR}/{@code CONTRIBUTOR}/{@code
   * NONE}/…), carried for the same reason {@link GitHubReviewClient.PullRequestComment} carries it:
   * it is the first check on who may clear an approve hold from the conversation. It grants nothing
   * by itself: the follow-up analyzer also requires GitHub's confirmation that the author holds
   * write access, so neither a drive-by commenter's comment nor a read-only member's counts.
   *
   * @param body the comment's text as every reader takes it, with its runs of combining marks cut
   * @param rawBody the text as GitHub holds it. It is never read from JSON: it is kept from {@code
   *     body} as that came in. Only what edits the bot's own comment in place takes it, to find in
   *     the comment what it wrote there and to write the rest back unchanged: a path the bot posted
   *     as written can hold a longer run than {@code body} keeps
   */
  record IssueComment(
      long id,
      String body,
      GitHubReviewClient.ReviewResponse.User user,
      @JsonProperty("author_association") String authorAssociation,
      @JsonProperty("created_at") String createdAt,
      @JsonIgnore String rawBody) {

    /** The text comes in with its runs of combining marks cut ({@link CombiningMarks}). */
    public IssueComment {
      // Whatever a caller or the JSON hands in, the kept text is the body as it came.
      rawBody = body;
      body = CombiningMarks.bounded(body);
    }

    /** A comment as it is read: its text is both what is kept as it came and what is cut. */
    public IssueComment(
        long id,
        String body,
        GitHubReviewClient.ReviewResponse.User user,
        String authorAssociation,
        String createdAt) {
      this(id, body, user, authorAssociation, createdAt, null);
    }

    /** Back-compat convenience for callers/tests that carry no creation time. */
    public IssueComment(
        long id,
        String body,
        GitHubReviewClient.ReviewResponse.User user,
        String authorAssociation) {
      this(id, body, user, authorAssociation, null);
    }

    /**
     * Back-compat convenience for callers/tests that carry no author association. Defaults it to
     * {@code null}, which the analyzer treats as not write-capable — the safe direction, since a
     * comment with an unknown association must not clear a hold.
     */
    public IssueComment(long id, String body, GitHubReviewClient.ReviewResponse.User user) {
      this(id, body, user, null);
    }

    /** Convenience constructor for callers that never edit the comment. */
    public IssueComment(String body, GitHubReviewClient.ReviewResponse.User user) {
      this(0, body, user, null);
    }
  }
}
