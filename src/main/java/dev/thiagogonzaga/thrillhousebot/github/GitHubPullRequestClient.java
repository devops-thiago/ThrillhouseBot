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

import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import java.util.List;

/**
 * The reads of a pull request and the repository it changes, made with an installation token the
 * caller already holds. {@link GitHubPullRequestReads} makes each one through hub4j. The {@code
 * Once} methods make one attempt; callers use the others, which heal a rejected credential (#626).
 * The {@code accept} argument is not sent: hub4j chooses the media type.
 */
public interface GitHubPullRequestClient {

  // GitHub serves 30 PR files per page by default (100 max) and caps listings at 3000 files.
  int FILES_PER_PAGE = 100;
  int MAX_FILE_PAGES = 30;

  /** One HTTP attempt at reading a PR. Callers want {@link #getPullRequest} instead. */
  PullRequestDetails getPullRequestOnce(
      String auth, String accept, String owner, String repo, int pullNumber);

  /**
   * Reads a PR, minting a fresh installation token and repeating the GET once when GitHub rejects
   * the credential (#626) — a read late in a long review carries the token resolved at its start,
   * and a 401 leaves nothing to repair afterwards, unlike a write it simply never happened. See
   * {@link GitHubTokenRefresh}.
   */
  default PullRequestDetails getPullRequest(
      String auth, String accept, String owner, String repo, int pullNumber) {
    return GitHubIdempotentRetry.DEFAULT.retrying(
        "PR read " + owner + "/" + repo + "#" + pullNumber,
        auth,
        credential -> getPullRequestOnce(credential, accept, owner, repo, pullNumber));
  }

  /** One attempt at the whole file listing. Callers want {@link #getPullRequestFiles} instead. */
  List<FileDiff> getPullRequestFilesOnce(
      String auth, String accept, String owner, String repo, int pullNumber);

  /**
   * Every changed file in the PR, in pages of {@value #FILES_PER_PAGE} up to {@value
   * #MAX_FILE_PAGES} pages. Without pagination GitHub returns only the first 30 files, silently
   * truncating the diff (and therefore the review) for larger PRs.
   */
  default List<FileDiff> getPullRequestFiles(
      String auth, String accept, String owner, String repo, int pullNumber) {
    return GitHubIdempotentRetry.DEFAULT.retrying(
        "PR files of " + owner + "/" + repo + "#" + pullNumber,
        auth,
        credential -> getPullRequestFilesOnce(credential, accept, owner, repo, pullNumber));
  }

  /** One HTTP attempt at a comparison. Callers want {@link #compareCommits} instead. */
  CompareResponse compareCommitsOnce(
      String auth, String accept, String owner, String repo, String base, String head);

  /** Compares two commits, healing a rejected credential once (#626). */
  default CompareResponse compareCommits(
      String auth, String accept, String owner, String repo, String base, String head) {
    return GitHubIdempotentRetry.DEFAULT.retrying(
        "compare " + base + "..." + head + " on " + owner + "/" + repo,
        auth,
        credential -> compareCommitsOnce(credential, accept, owner, repo, base, head));
  }

  /** One HTTP attempt at reading a file. Callers want {@link #getFileContent} instead. */
  FileContent getFileContentOnce(
      String auth, String accept, String owner, String repo, String path, String ref);

  /**
   * Reads one file's content at a ref, healing a rejected credential once (#626). The path comes
   * from model output and repository files, so one that is not a plain repository-relative path
   * ({@link #isRepositoryRelative}) is answered as a missing file without a request: the URL it
   * would build could address another endpoint of the API.
   */
  default FileContent getFileContent(
      String auth, String accept, String owner, String repo, String path, String ref) {
    if (!isRepositoryRelative(path)) {
      return null;
    }
    return GitHubIdempotentRetry.DEFAULT.retrying(
        "file content of " + path + " on " + owner + "/" + repo,
        auth,
        credential -> getFileContentOnce(credential, accept, owner, repo, path, ref));
  }

  /**
   * Whether {@code path} names a file inside the repository: not blank, no leading {@code /}, and
   * no {@code ..} segment under either separator. A name that only contains two dots, such as
   * {@code a..b.txt}, is an ordinary file.
   */
  static boolean isRepositoryRelative(String path) {
    if (path == null || path.isBlank() || path.startsWith("/") || path.startsWith("\\")) {
      return false;
    }
    for (var segment : path.split("[/\\\\]", -1)) {
      if (segment.equals("..")) {
        return false;
      }
    }
    return true;
  }

  /**
   * The repository's file listing at a ref. {@code recursive=1} walks every directory so a caller
   * can locate a file by name without probing paths; GitHub caps the response and sets {@code
   * truncated} when it did.
   *
   * @param treeSha a tree SHA, commit SHA, branch or tag name
   */
  TreeResponse getTreeOnce(
      String auth, String accept, String owner, String repo, String treeSha, String recursive);

  /** Reads a tree listing, healing a rejected credential once (#626). */
  default TreeResponse getTree(
      String auth, String accept, String owner, String repo, String treeSha, String recursive) {
    return GitHubIdempotentRetry.DEFAULT.retrying(
        "tree of " + owner + "/" + repo + " at " + treeSha,
        auth,
        credential -> getTreeOnce(credential, accept, owner, repo, treeSha, recursive));
  }

  record PullRequestDetails(
      String title,
      String body,
      Ref head,
      Ref base,
      int changedFiles,
      int additions,
      int deletions,
      // open or closed (a merged pull request is closed); null when GitHub gives none.
      String state,
      // false when GitHub gives none.
      boolean draft,
      // The login that opened it; null when the account is gone.
      String author,
      // The numeric id of the repository it is in; 0 when GitHub gives none.
      long repositoryId,
      // That repository's default branch; null when GitHub gives none.
      String defaultBranch) {

    /** The text comes in with its runs of combining marks cut ({@link CombiningMarks}). */
    public PullRequestDetails {
      title = CombiningMarks.bounded(title);
      body = CombiningMarks.bounded(body);
    }

    /**
     * Starts the details of a pull request with nothing known: no title, no description, no head
     * and no base, zero changed files, additions and deletions, no state, not a draft, no author
     * and no repository. It takes no argument: the title and the description are adjacent strings,
     * the head and the base adjacent refs, and the three counts adjacent {@code int}s, so each is
     * set by name. The component names are GitHub's field names.
     */
    public static Builder builder() {
      return new Builder();
    }

    /**
     * A builder holding every component of these details, for a copy that changes some of them. A
     * component added to the record must be added here too, or a copy carries its default.
     */
    public Builder toBuilder() {
      return new Builder()
          .title(title)
          .body(body)
          .head(head)
          .base(base)
          .changedFiles(changedFiles)
          .additions(additions)
          .deletions(deletions)
          .state(state)
          .draft(draft)
          .author(author)
          .repositoryId(repositoryId)
          .defaultBranch(defaultBranch);
    }

    /**
     * Builds a {@link PullRequestDetails} by component name; see {@link
     * PullRequestDetails#builder}.
     */
    public static final class Builder {
      private String title;
      private String body;
      private Ref head;
      private Ref base;
      private int changedFiles;
      private int additions;
      private int deletions;
      private String state;
      private boolean draft;
      private String author;
      private long repositoryId;
      private String defaultBranch;

      private Builder() {}

      public Builder title(String title) {
        this.title = title;
        return this;
      }

      public Builder body(String body) {
        this.body = body;
        return this;
      }

      public Builder head(Ref head) {
        this.head = head;
        return this;
      }

      public Builder base(Ref base) {
        this.base = base;
        return this;
      }

      public Builder changedFiles(int changedFiles) {
        this.changedFiles = changedFiles;
        return this;
      }

      public Builder additions(int additions) {
        this.additions = additions;
        return this;
      }

      public Builder deletions(int deletions) {
        this.deletions = deletions;
        return this;
      }

      /** GitHub's word for the state: open or closed (a merged pull request is closed). */
      public Builder state(String state) {
        this.state = state;
        return this;
      }

      public Builder draft(boolean draft) {
        this.draft = draft;
        return this;
      }

      /** The login that opened the pull request; null, the default, when the account is gone. */
      public Builder author(String author) {
        this.author = author;
        return this;
      }

      /** The numeric id of the repository the pull request is in. */
      public Builder repositoryId(long repositoryId) {
        this.repositoryId = repositoryId;
        return this;
      }

      /** The default branch of the repository the pull request is in. */
      public Builder defaultBranch(String defaultBranch) {
        this.defaultBranch = defaultBranch;
        return this;
      }

      public PullRequestDetails build() {
        return new PullRequestDetails(
            title,
            body,
            head,
            base,
            changedFiles,
            additions,
            deletions,
            state,
            draft,
            author,
            repositoryId,
            defaultBranch);
      }
    }
  }

  record Ref(String sha, String ref, RefRepo repo) {
    public Ref(String sha) {
      this(sha, null, null);
    }

    public Ref(String sha, String ref) {
      this(sha, ref, null);
    }
  }

  /** The repository a PR ref lives in; used to detect fork PRs (head repo ≠ base repo). */
  record RefRepo(String fullName) {}

  record FileDiff(
      String filename,
      String status, // added, modified, removed, renamed
      int additions,
      int deletions,
      int changes,
      String patch,
      String previousFilename,
      // The file's blob SHA at the pull request's head (#1319); null when GitHub gives none.
      String sha,
      // True for a file on the withheld list (#1959): nothing renders its patch. The copy every
      // reader but the bot's own checks gets keeps the hunks and the side of each line, no text.
      boolean withheld) {

    /**
     * Starts a file named as GitHub names it, with nothing else known: no status, no line counts,
     * no patch text, as GitHub gives none for a binary file or a diff too large to show, no rename
     * source and no blob SHA. The three counts are adjacent {@code int}s, and the patch, the rename
     * source and the SHA adjacent strings, so each is set by name. The component names are GitHub's
     * field names.
     */
    public static Builder builder(String filename) {
      return new Builder(filename);
    }

    /**
     * A builder holding every component of this file, for a copy that changes some of them. A
     * component added to the record must be added here too, or a copy carries its default.
     */
    public Builder toBuilder() {
      return new Builder(filename)
          .status(status)
          .additions(additions)
          .deletions(deletions)
          .changes(changes)
          .patch(patch)
          .previousFilename(previousFilename)
          .sha(sha)
          .withheld(withheld);
    }

    /** Builds a {@link FileDiff} by component name; see {@link FileDiff#builder}. */
    public static final class Builder {
      private final String filename;
      private String status;
      private int additions;
      private int deletions;
      private int changes;
      private String patch;
      private String previousFilename;
      private String sha;
      private boolean withheld;

      private Builder(String filename) {
        this.filename = filename;
      }

      /** GitHub's word for the change: added, modified, removed or renamed. */
      public Builder status(String status) {
        this.status = status;
        return this;
      }

      public Builder additions(int additions) {
        this.additions = additions;
        return this;
      }

      public Builder deletions(int deletions) {
        this.deletions = deletions;
        return this;
      }

      public Builder changes(int changes) {
        this.changes = changes;
        return this;
      }

      public Builder patch(String patch) {
        this.patch = patch;
        return this;
      }

      public Builder previousFilename(String previousFilename) {
        this.previousFilename = previousFilename;
        return this;
      }

      public Builder sha(String sha) {
        this.sha = sha;
        return this;
      }

      /** Marks a file whose content is never sent to a model; see {@code WithheldFiles}. */
      public Builder withheld(boolean withheld) {
        this.withheld = withheld;
        return this;
      }

      public FileDiff build() {
        return new FileDiff(
            filename,
            status,
            additions,
            deletions,
            changes,
            patch,
            previousFilename,
            sha,
            withheld);
      }
    }
  }

  /**
   * A comparison of two commits. {@code status} is GitHub's word for how the head relates to the
   * base ({@code ahead}, {@code behind}, {@code identical} or {@code diverged}); with a three-dot
   * comparison, {@code files} is the change from their merge base, which is the change from the
   * base only when the head is {@code ahead} of it or {@code identical} to it.
   */
  record CompareResponse(int totalCommits, List<FileDiff> files, String status) {
    public CompareResponse {
      files = files == null ? List.of() : List.copyOf(files);
    }

    /** A comparison whose status is not known. */
    public CompareResponse(int totalCommits, List<FileDiff> files) {
      this(totalCommits, files, null);
    }
  }

  record FileContent(
      String name,
      String path,
      String content, // Base64-encoded
      String encoding, // "base64"
      long size) {}

  /**
   * One entry of a git tree listing; {@code type} is {@code blob}, {@code tree} or {@code commit},
   * and {@code mode} is git's file mode, such as {@code 100644} or {@code 100755}.
   */
  record TreeEntry(String path, String type, long size, String mode) {
    public TreeEntry(String path, String type, long size) {
      this(path, type, size, null);
    }
  }

  /**
   * A git tree listing; {@code truncated} is true when GitHub dropped entries from the response.
   */
  record TreeResponse(String sha, List<TreeEntry> tree, boolean truncated) {
    public TreeResponse {
      tree = tree == null ? List.of() : List.copyOf(tree);
    }
  }
}
