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

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

/**
 * Git Data API: read a commit's tree and write trees, commits, and branch refs, plus the call that
 * opens a pull request from the written branch. Used by the {@code /fix} command to commit a
 * proposed fix onto a bot-owned branch without a local clone. The Git Data writes require the App's
 * {@code contents: write} permission.
 */
@RegisterRestClient(configKey = "github-api")
@RegisterProvider(GitHubErrorLogger.class)
@RegisterProvider(GitHubRestClientOptions.class)
public interface GitHubGitDataClient {

  /** One HTTP attempt at reading a commit. Callers want {@link #getCommit} instead. */
  @GET
  @Path("/repos/{owner}/{repo}/git/commits/{commitSha}")
  @Produces(MediaType.APPLICATION_JSON)
  GitCommit getCommitOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("commitSha") String commitSha);

  /** Reads a commit, healing a rejected credential once (#626). */
  default GitCommit getCommit(
      String auth, String accept, String owner, String repo, String commitSha) {
    return GitHubIdempotentRetry.DEFAULT.retrying(
        "commit read " + owner + "/" + repo,
        auth,
        credential -> getCommitOnce(credential, accept, owner, repo, commitSha));
  }

  /** One HTTP attempt at writing a tree. Callers want {@link #createTree} instead. */
  @POST
  @Path("/repos/{owner}/{repo}/git/trees")
  @Produces(MediaType.APPLICATION_JSON)
  @Consumes(MediaType.APPLICATION_JSON)
  GitObject createTreeOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      CreateTreeRequest request);

  /** Writes a tree through {@link GitHubWriteRetry}, like the bot's other writes. */
  default GitObject createTree(
      String auth, String accept, String owner, String repo, CreateTreeRequest request) {
    return GitHubWriteRetry.DEFAULT.call(
        "writing a tree on " + owner + "/" + repo,
        auth,
        credential -> createTreeOnce(credential, accept, owner, repo, request));
  }

  /** One HTTP attempt at writing a commit. Callers want {@link #createCommit} instead. */
  @POST
  @Path("/repos/{owner}/{repo}/git/commits")
  @Produces(MediaType.APPLICATION_JSON)
  @Consumes(MediaType.APPLICATION_JSON)
  GitObject createCommitOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      CreateCommitRequest request);

  /** Writes a commit through {@link GitHubWriteRetry}. */
  default GitObject createCommit(
      String auth, String accept, String owner, String repo, CreateCommitRequest request) {
    return GitHubWriteRetry.DEFAULT.call(
        "writing a commit on " + owner + "/" + repo,
        auth,
        credential -> createCommitOnce(credential, accept, owner, repo, request));
  }

  /** One HTTP attempt at creating a branch ref. Callers want {@link #createRef} instead. */
  @POST
  @Path("/repos/{owner}/{repo}/git/refs")
  @Produces(MediaType.APPLICATION_JSON)
  @Consumes(MediaType.APPLICATION_JSON)
  GitObject createRefOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      CreateRefRequest request);

  /** Creates a branch ref through {@link GitHubWriteRetry}. */
  default GitObject createRef(
      String auth, String accept, String owner, String repo, CreateRefRequest request) {
    return GitHubWriteRetry.DEFAULT.call(
        "creating a branch ref on " + owner + "/" + repo,
        auth,
        credential -> createRefOnce(credential, accept, owner, repo, request));
  }

  /**
   * One HTTP attempt at opening a pull request. Callers want {@link #createPullRequest} instead.
   */
  @POST
  @Path("/repos/{owner}/{repo}/pulls")
  @Produces(MediaType.APPLICATION_JSON)
  @Consumes(MediaType.APPLICATION_JSON)
  CreatedPullRequest createPullRequestOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      CreatePullRequestRequest request);

  /** Opens a pull request from a branch written through {@link #createRef}. */
  default CreatedPullRequest createPullRequest(
      String auth, String accept, String owner, String repo, CreatePullRequestRequest request) {
    return GitHubWriteRetry.DEFAULT.call(
        "opening a pull request on " + owner + "/" + repo,
        auth,
        credential -> createPullRequestOnce(credential, accept, owner, repo, request));
  }

  /**
   * The namespace of every branch the bot writes. A branch is only ever deleted inside it: the
   * delete call's path names this namespace itself, so it cannot address a branch a person owns.
   */
  String BOT_BRANCH_NAMESPACE = "thrillhousebot/";

  /** One HTTP attempt at deleting a bot branch. Callers want {@link #deleteBotBranch} instead. */
  @DELETE
  @Path("/repos/{owner}/{repo}/git/refs/heads/thrillhousebot/{name}")
  void deleteBotBranchOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("name") String name);

  /**
   * Deletes the branch {@link #BOT_BRANCH_NAMESPACE}{@code name} through {@link GitHubWriteRetry}.
   *
   * @throws IllegalArgumentException without a request when {@code name} is not shaped like a fix
   *     branch ({@code fix-<pull request>-<comment>-<7 hex digits>}): after the {@code fix-} prefix
   *     the name holds only digits, lower-case hex and dashes, so it cannot leave the namespace
   *     however it is read
   */
  default void deleteBotBranch(String auth, String accept, String owner, String repo, String name) {
    if (name == null || !name.matches("fix-\\d+-\\d+-[0-9a-f]{7}")) {
      throw new IllegalArgumentException("not a fix branch name: " + name);
    }
    GitHubWriteRetry.DEFAULT.call(
        "deleting branch " + BOT_BRANCH_NAMESPACE + name + " on " + owner + "/" + repo,
        auth,
        credential -> {
          deleteBotBranchOnce(credential, accept, owner, repo, name);
          return null;
        });
  }

  /** A commit object; only the tree pointer is read here. */
  record GitCommit(String sha, TreeRef tree) {}

  record TreeRef(String sha) {}

  /**
   * One entry of a tree write. {@code content} carries the new UTF-8 file text inline — GitHub
   * creates the blob implicitly — with {@code type} {@code blob} and the file's {@code mode}:
   * {@link #REGULAR_FILE} or {@link #EXECUTABLE_FILE}. GitHub takes the mode of a listed entry from
   * the request, not from {@code base_tree}, so an edited file keeps its mode only when it is sent.
   */
  record TreeEntry(String path, String mode, String type, String content) {
    public static final String REGULAR_FILE = "100644";
    public static final String EXECUTABLE_FILE = "100755";

    /** A file entry with inline content, stored with {@code mode}. */
    public static TreeEntry file(String path, String mode, String content) {
      return new TreeEntry(path, mode, "blob", content);
    }
  }

  /** Tree write layered on {@code base_tree} so unlisted paths are carried over unchanged. */
  record CreateTreeRequest(@JsonProperty("base_tree") String baseTree, List<TreeEntry> tree) {
    public CreateTreeRequest {
      tree = tree == null ? List.of() : List.copyOf(tree);
    }
  }

  record CreateCommitRequest(String message, String tree, List<String> parents) {
    public CreateCommitRequest {
      parents = parents == null ? List.of() : List.copyOf(parents);
    }
  }

  /** {@code ref} must be fully qualified, e.g. {@code refs/heads/thrillhousebot/fix-12}. */
  record CreateRefRequest(String ref, String sha) {}

  /** A created git object (tree, commit, or ref target); only the sha is read. */
  record GitObject(String sha) {}

  record CreatePullRequestRequest(
      String title,
      String body,
      String head,
      String base,
      @JsonProperty("maintainer_can_modify") boolean maintainerCanModify) {}

  record CreatedPullRequest(int number, @JsonProperty("html_url") String htmlUrl) {}
}
