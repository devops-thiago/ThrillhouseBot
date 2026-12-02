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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

/**
 * GitHub <a href="https://docs.github.com/en/rest/reactions/reactions">reactions API</a> for PR
 * conversation comments and inline review comments. Create and list ride on the existing {@code
 * issues: write} / {@code pull_requests: write} app permissions — no manifest change. GitHub Apps
 * do not receive a {@code reaction} webhook event, so listing is how finding feedback (#324) is
 * captured.
 */
@RegisterRestClient(configKey = "github-api")
@RegisterProvider(GitHubErrorLogger.class)
@RegisterProvider(GitHubRestClientOptions.class)
public interface GitHubReactionClient {

  /**
   * One HTTP attempt at reacting to a conversation comment. Callers want {@link
   * #createIssueCommentReaction} instead.
   */
  @POST
  @Path("/repos/{owner}/{repo}/issues/comments/{commentId}/reactions")
  @Produces(MediaType.APPLICATION_JSON)
  @Consumes(MediaType.APPLICATION_JSON)
  void createIssueCommentReactionOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("commentId") long commentId,
      CreateReactionRequest request);

  /**
   * Reacts to a conversation comment, repeating the call once with a replacement token when GitHub
   * rejects the credential. GitHub keeps one reaction of a kind per user, so a repeat adds nothing.
   */
  default void createIssueCommentReaction(
      String auth,
      String accept,
      String owner,
      String repo,
      long commentId,
      CreateReactionRequest request) {
    GitHubTokenRefresh.SHARED.retrying(
        "reaction to comment " + commentId + " on " + owner + "/" + repo,
        auth,
        credential -> {
          createIssueCommentReactionOnce(credential, accept, owner, repo, commentId, request);
          return null;
        });
  }

  /**
   * One HTTP attempt at reacting to an inline comment. Callers want {@link
   * #createReviewCommentReaction} instead.
   */
  @POST
  @Path("/repos/{owner}/{repo}/pulls/comments/{commentId}/reactions")
  @Produces(MediaType.APPLICATION_JSON)
  @Consumes(MediaType.APPLICATION_JSON)
  void createReviewCommentReactionOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("commentId") long commentId,
      CreateReactionRequest request);

  /** Reacts to an inline comment, with the same repeat as {@link #createIssueCommentReaction}. */
  default void createReviewCommentReaction(
      String auth,
      String accept,
      String owner,
      String repo,
      long commentId,
      CreateReactionRequest request) {
    GitHubTokenRefresh.SHARED.retrying(
        "reaction to inline comment " + commentId + " on " + owner + "/" + repo,
        auth,
        credential -> {
          createReviewCommentReactionOnce(credential, accept, owner, repo, commentId, request);
          return null;
        });
  }

  // GitHub serves up to 100 reactions per page.
  int REACTIONS_PER_PAGE = 100;
  int MAX_REACTION_PAGES = 10;

  @GET
  @Path("/repos/{owner}/{repo}/pulls/comments/{commentId}/reactions")
  @Produces(MediaType.APPLICATION_JSON)
  List<Reaction> listReviewCommentReactionsOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("commentId") long commentId,
      @QueryParam("content") String content,
      @QueryParam("per_page") int perPage,
      @QueryParam("page") int page);

  /**
   * One page of an inline comment's reactions, healing a rejected credential per page (#626).
   * Mirrors the annotated method's parameter list one-to-one — GitHub's endpoint takes exactly
   * these arguments, so bundling them would only add a shape the wire does not have (java:S107).
   */
  @SuppressWarnings("java:S107")
  default List<Reaction> listReviewCommentReactions(
      String auth,
      String accept,
      String owner,
      String repo,
      long commentId,
      String content,
      int perPage,
      int page) {
    return GitHubTokenRefresh.SHARED.retrying(
        "reactions page " + page + " of inline comment " + commentId + " on " + owner + "/" + repo,
        auth,
        credential ->
            listReviewCommentReactionsOnce(
                credential, accept, owner, repo, commentId, content, perPage, page));
  }

  @GET
  @Path("/repos/{owner}/{repo}/issues/comments/{commentId}/reactions")
  @Produces(MediaType.APPLICATION_JSON)
  List<Reaction> listIssueCommentReactionsOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("commentId") long commentId,
      @QueryParam("content") String content,
      @QueryParam("per_page") int perPage,
      @QueryParam("page") int page);

  /**
   * One page of an issue comment's reactions, healing a rejected credential per page (#626).
   * Mirrors the annotated method's parameter list one-to-one — GitHub's endpoint takes exactly
   * these arguments, so bundling them would only add a shape the wire does not have (java:S107).
   */
  @SuppressWarnings("java:S107")
  default List<Reaction> listIssueCommentReactions(
      String auth,
      String accept,
      String owner,
      String repo,
      long commentId,
      String content,
      int perPage,
      int page) {
    return GitHubTokenRefresh.SHARED.retrying(
        "reactions page " + page + " of issue comment " + commentId + " on " + owner + "/" + repo,
        auth,
        credential ->
            listIssueCommentReactionsOnce(
                credential, accept, owner, repo, commentId, content, perPage, page));
  }

  /** One of GitHub's fixed reaction contents, e.g. {@code eyes}. */
  record CreateReactionRequest(String content) {}

  @RegisterForReflection
  @JsonIgnoreProperties(ignoreUnknown = true)
  record Reaction(
      long id, String content, User user, @JsonProperty("created_at") String createdAt) {

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record User(String login, long id) {}
  }
}
