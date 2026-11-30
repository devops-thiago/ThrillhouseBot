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
package dev.thiagogonzaga.thrillhousebot.webhook;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.thiagogonzaga.thrillhousebot.review.CombiningMarks;
import io.quarkus.runtime.annotations.RegisterForReflection;
import java.util.List;
import java.util.Objects;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record WebhookPayload(
    String action,
    @JsonProperty("pull_request") PullRequest pullRequest,
    Repository repository,
    Installation installation,
    Issue issue,
    Comment comment,
    @JsonProperty("check_run") CheckRun checkRun,
    @JsonProperty("check_suite") CheckSuite checkSuite,
    // Fields below are populated only on status events (a commit status reported through the
    // legacy Commit Status API); null otherwise.
    String sha,
    String state,
    String context,
    // Fields below are populated only on installation_repositories events; empty otherwise.
    @JsonProperty("repositories_added") List<RepositoryRef> repositoriesAdded,
    @JsonProperty("repositories_removed") List<RepositoryRef> repositoriesRemoved) {

  public WebhookPayload {
    // An unmodifiable copy without null entries; empty when the event carries no list.
    repositoriesAdded =
        repositoriesAdded == null
            ? List.of()
            : List.copyOf(repositoriesAdded.stream().filter(Objects::nonNull).toList());
    repositoriesRemoved =
        repositoriesRemoved == null
            ? List.of()
            : List.copyOf(repositoriesRemoved.stream().filter(Objects::nonNull).toList());
  }

  /** A repository as installation_repositories events list it. */
  @RegisterForReflection
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record RepositoryRef(long id, @JsonProperty("full_name") String fullName) {}

  @RegisterForReflection
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record PullRequest(
      int number,
      String title,
      Head head,
      Base base,
      User user,
      String body,
      boolean draft,
      List<Label> labels) {
    public PullRequest {
      title = CombiningMarks.bounded(title);
      body = CombiningMarks.bounded(body);
      labels = labels == null ? List.of() : List.copyOf(labels);
    }
  }

  @RegisterForReflection
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Label(String name) {}

  @RegisterForReflection
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Head(String sha, String ref) {}

  @RegisterForReflection
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Base(String sha, String ref) {}

  @RegisterForReflection
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record User(String login, long id) {}

  @RegisterForReflection
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Repository(
      long id,
      @JsonProperty("full_name") String fullName,
      String name,
      @JsonProperty("default_branch") String defaultBranch,
      User owner) {}

  @RegisterForReflection
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Installation(long id, Account account) {
    /**
     * The account the App is installed on, when the payload includes it. GitHub sends it on
     * installation events; most other events carry only the installation id.
     */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Account(String login) {}
  }

  @RegisterForReflection
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Issue(
      int number,
      String title,
      String body,
      String state,
      @JsonProperty("pull_request") PullRequestLink pullRequest) {

    public Issue {
      title = CombiningMarks.bounded(title);
      body = CombiningMarks.bounded(body);
    }

    /** An issue whose state is not known, which reads as open. */
    public Issue(int number, String title, String body, PullRequestLink pullRequest) {
      this(number, title, body, null, pullRequest);
    }

    /**
     * Whether GitHub reported the issue as closed, which for a pull request covers a merged one too
     * (#1458). An absent state reads as open, so a payload without it is handled as before.
     */
    public boolean closed() {
      return "closed".equalsIgnoreCase(state);
    }
  }

  @RegisterForReflection
  public record PullRequestLink(
      String url,
      @JsonProperty("html_url") String htmlUrl,
      @JsonProperty("diff_url") String diffUrl,
      @JsonProperty("patch_url") String patchUrl) {}

  @RegisterForReflection
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Comment(
      long id,
      String body,
      User user,
      @JsonProperty("author_association") String authorAssociation,
      // Fields below are populated only on pull_request_review_comment events; null otherwise.
      @JsonProperty("in_reply_to_id") Long inReplyToId,
      String path,
      @JsonProperty("diff_hunk") String diffHunk) {

    /**
     * A comment's text is read by word-boundary patterns before anything is known about its author
     * (the command and mention detection), so its runs of combining marks are cut where it comes in
     * ({@link CombiningMarks}). The diff hunk stays as GitHub sent it.
     */
    public Comment {
      body = CombiningMarks.bounded(body);
    }
  }

  @RegisterForReflection
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record CheckRun(
      long id,
      @JsonProperty("head_sha") String headSha,
      String status,
      String conclusion,
      App app,
      @JsonProperty("check_suite") CheckSuite checkSuite) {}

  @RegisterForReflection
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record App(long id) {}

  @RegisterForReflection
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record CheckSuite(
      @JsonProperty("head_sha") String headSha,
      @JsonProperty("head_branch") String headBranch,
      App app) {}

  @RegisterForReflection
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record RequestedAction(String identifier) {}
}
