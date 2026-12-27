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
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

@RegisterRestClient(configKey = "github-api")
@RegisterProvider(GitHubErrorLogger.class)
@RegisterProvider(GitHubRestClientOptions.class)
public interface GitHubCheckRunClient {

  // GitHub serves 30 rows per page by default; 100 is the maximum.
  int CI_PER_PAGE = 100;
  int CI_MAX_PAGES = 50;

  /** One HTTP attempt at creating a check run. Callers want {@link #createCheckRun} instead. */
  @POST
  @Path("/repos/{owner}/{repo}/check-runs")
  @Produces(MediaType.APPLICATION_JSON)
  @Consumes(MediaType.APPLICATION_JSON)
  CheckRunResponse createCheckRunOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      CreateCheckRunRequest request);

  /**
   * Creates a check run, repeating the call once with a replacement token when GitHub rejects the
   * credential. A rejected call created nothing, so the repeat cannot leave two check runs.
   */
  default CheckRunResponse createCheckRun(
      String auth, String accept, String owner, String repo, CreateCheckRunRequest request) {
    return GitHubTokenRefresh.SHARED.retrying(
        "check run creation on " + owner + "/" + repo,
        auth,
        credential -> createCheckRunOnce(credential, accept, owner, repo, request));
  }

  /** One HTTP attempt at updating a check run. Callers want {@link #updateCheckRun} instead. */
  @PATCH
  @Path("/repos/{owner}/{repo}/check-runs/{checkRunId}")
  @Produces(MediaType.APPLICATION_JSON)
  @Consumes(MediaType.APPLICATION_JSON)
  void updateCheckRunOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("checkRunId") long checkRunId,
      UpdateCheckRunRequest request);

  /**
   * Updates a check run, minting a fresh installation token and repeating the PATCH once when
   * GitHub rejects the credential (#624).
   *
   * <p>This is the call that decides whether a review's merge gate ends up green, red, or stuck in
   * neither. It runs after the model work and after the review has been posted, which is exactly
   * where a token read at the top of a long review has expired — in the incident this fixes, the
   * completion update, its conclusion-only fallback and the mark-as-failed update all drew 401 in
   * the same second, leaving the check run permanently in progress on a PR whose review had already
   * finished. A PATCH against a known check-run id is also the least ambiguous write there is:
   * repeating it either applies the same state or nothing, never a duplicate. See {@link
   * GitHubTokenRefresh}.
   */
  default void updateCheckRun(
      String auth,
      String accept,
      String owner,
      String repo,
      long checkRunId,
      UpdateCheckRunRequest request) {
    GitHubTokenRefresh.SHARED.retrying(
        "check run " + checkRunId + " on " + owner + "/" + repo,
        auth,
        credential -> {
          updateCheckRunOnce(credential, accept, owner, repo, checkRunId, request);
          return null;
        });
  }

  @GET
  @Path("/repos/{owner}/{repo}/branches/{branch}/protection/required_status_checks")
  @Produces(MediaType.APPLICATION_JSON)
  RequiredStatusChecks getRequiredStatusChecksOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("branch") String branch);

  /** Reads a branch's required status checks, healing a rejected credential once (#626). */
  default RequiredStatusChecks getRequiredStatusChecks(
      String auth, String accept, String owner, String repo, String branch) {
    return GitHubIdempotentRetry.DEFAULT.retrying(
        "required status checks of " + branch + " on " + owner + "/" + repo,
        auth,
        credential -> getRequiredStatusChecksOnce(credential, accept, owner, repo, branch));
  }

  /**
   * Effective rules for a branch, aggregating both repository and organization rulesets. Unlike
   * {@link #getRequiredStatusChecks}, this surfaces required checks configured via the modern
   * rulesets feature and needs only read access (not admin). Returns an empty list when no ruleset
   * governs the branch.
   */
  @GET
  @Path("/repos/{owner}/{repo}/rules/branches/{branch}")
  @Produces(MediaType.APPLICATION_JSON)
  List<BranchRule> getBranchRulesOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("branch") String branch);

  /** Reads a branch's effective rules, healing a rejected credential once (#626). */
  default List<BranchRule> getBranchRules(
      String auth, String accept, String owner, String repo, String branch) {
    return GitHubIdempotentRetry.DEFAULT.retrying(
        "branch rules of " + branch + " on " + owner + "/" + repo,
        auth,
        credential -> getBranchRulesOnce(credential, accept, owner, repo, branch));
  }

  @GET
  @Path("/repos/{owner}/{repo}/commits/{ref}/check-runs")
  @Produces(MediaType.APPLICATION_JSON)
  CheckRunsResponse getCheckRunsOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("ref") String ref,
      @QueryParam("per_page") @DefaultValue("100") int perPage,
      @QueryParam("page") @DefaultValue("1") int page);

  /** One page of a ref's check runs, healing a rejected credential per page (#626). */
  default CheckRunsResponse getCheckRuns(
      String auth, String accept, String owner, String repo, String ref, int perPage, int page) {
    return GitHubIdempotentRetry.DEFAULT.retrying(
        "check runs page " + page + " of " + ref + " on " + owner + "/" + repo,
        auth,
        credential -> getCheckRunsOnce(credential, accept, owner, repo, ref, perPage, page));
  }

  @GET
  @Path("/repos/{owner}/{repo}/commits/{ref}/check-runs")
  @Produces(MediaType.APPLICATION_JSON)
  CheckRunsResponse getNamedCheckRunsOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("ref") String ref,
      @QueryParam("check_name") String name,
      @QueryParam("filter") String filter,
      @QueryParam("per_page") int perPage);

  /**
   * Up to {@value #CI_PER_PAGE} check runs called {@code name} on {@code ref}, earlier ones of the
   * same name included (#1879). {@link #getCheckRuns} gets only the latest of a name, which hides
   * the one another pull request or an earlier review of the commit left behind.
   */
  default List<CheckRunsResponse.CheckRun> getNamedCheckRuns(
      String auth, String accept, String owner, String repo, String ref, String name) {
    var response =
        GitHubIdempotentRetry.DEFAULT.retrying(
            "check runs named " + name + " of " + ref + " on " + owner + "/" + repo,
            auth,
            credential ->
                getNamedCheckRunsOnce(
                    credential, accept, owner, repo, ref, name, "all", CI_PER_PAGE));
    return response == null ? List.of() : response.checkRuns();
  }

  @GET
  @Path("/repos/{owner}/{repo}/commits/{ref}/status")
  @Produces(MediaType.APPLICATION_JSON)
  CombinedStatus getCombinedStatusOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("ref") String ref,
      @QueryParam("per_page") @DefaultValue("100") int perPage,
      @QueryParam("page") @DefaultValue("1") int page);

  /** One page of a ref's combined status, healing a rejected credential per page (#626). */
  default CombinedStatus getCombinedStatus(
      String auth, String accept, String owner, String repo, String ref, int perPage, int page) {
    return GitHubIdempotentRetry.DEFAULT.retrying(
        "combined status page " + page + " of " + ref + " on " + owner + "/" + repo,
        auth,
        credential -> getCombinedStatusOnce(credential, accept, owner, repo, ref, perPage, page));
  }

  /**
   * One page of a check run's annotations — the file/line-anchored messages a CI tool attached to
   * it (a failing test's assertion, a compiler error, a Code Scanning alert). Read only by the
   * opt-in CI-failure review context (#59), one page per detailed failing run, and the opt-in
   * static-analysis context (#34), one page per annotated run it reads, so the cost is bounded by
   * the caller.
   */
  @GET
  @Path("/repos/{owner}/{repo}/check-runs/{checkRunId}/annotations")
  @Produces(MediaType.APPLICATION_JSON)
  List<Annotation> listAnnotationsOnce(
      @HeaderParam("Authorization") String auth,
      @HeaderParam("Accept") String accept,
      @PathParam("owner") String owner,
      @PathParam("repo") String repo,
      @PathParam("checkRunId") long checkRunId,
      @QueryParam("per_page") int perPage);

  /** One page of a check run's annotations, healing a rejected credential once (#626). */
  default List<Annotation> listAnnotations(
      String auth, String accept, String owner, String repo, long checkRunId, int perPage) {
    return GitHubIdempotentRetry.DEFAULT.retrying(
        "annotations of check run " + checkRunId + " on " + owner + "/" + repo,
        auth,
        credential -> listAnnotationsOnce(credential, accept, owner, repo, checkRunId, perPage));
  }

  /**
   * All check runs for {@code ref}, paging through {@link #getCheckRuns} (full page → fetch the
   * next, short page → stop) and bounded by {@link #CI_MAX_PAGES}. Throws if a page response body
   * is {@code null} — the "could not read" signal callers need to distinguish from "no checks"
   * (GitHub returns an empty list, never null, past the last page) — so the caller's existing
   * exception handling reports it as unreadable.
   */
  default List<CheckRunsResponse.CheckRun> getAllCheckRuns(
      String auth, String accept, String owner, String repo, String ref) {
    var all = new ArrayList<CheckRunsResponse.CheckRun>();
    for (int page = 1; page <= CI_MAX_PAGES; page++) {
      var resp = getCheckRuns(auth, accept, owner, repo, ref, CI_PER_PAGE, page);
      if (resp == null) {
        throw new IllegalStateException("Null check runs response for " + ref + " page " + page);
      }
      var batch = resp.checkRuns();
      all.addAll(batch);
      if (batch.size() < CI_PER_PAGE) {
        break;
      }
    }
    return all;
  }

  /**
   * All commit-status details for {@code ref}, paging through {@link #getCombinedStatus} the same
   * way as {@link #getAllCheckRuns} and with the same null-body-throws-unreadable contract.
   */
  default List<CombinedStatus.StatusDetail> getAllCombinedStatus(
      String auth, String accept, String owner, String repo, String ref) {
    var all = new ArrayList<CombinedStatus.StatusDetail>();
    for (int page = 1; page <= CI_MAX_PAGES; page++) {
      var resp = getCombinedStatus(auth, accept, owner, repo, ref, CI_PER_PAGE, page);
      if (resp == null) {
        throw new IllegalStateException(
            "Null combined status response for " + ref + " page " + page);
      }
      var batch = resp.statuses();
      all.addAll(batch);
      if (batch.size() < CI_PER_PAGE) {
        break;
      }
    }
    return all;
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record RequiredStatusChecks(List<String> contexts, List<Check> checks) {
    public List<String> contexts() {
      return contexts == null ? List.of() : List.copyOf(contexts);
    }

    public List<Check> checks() {
      return checks == null ? List.of() : List.copyOf(checks);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Check(String context, @JsonProperty("app_id") Long appId) {}
  }

  /**
   * One rule returned by {@link #getBranchRules}. Each ruleset rule type carries a different {@code
   * parameters} shape; we model only the {@code required_status_checks} variant and let unknown
   * fields (and other rule types' parameters) be ignored.
   */
  @JsonIgnoreProperties(ignoreUnknown = true)
  record BranchRule(String type, Parameters parameters) {
    private static final String REQUIRED_STATUS_CHECKS = "required_status_checks";

    public boolean isRequiredStatusChecks() {
      return REQUIRED_STATUS_CHECKS.equals(type);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Parameters(
        @JsonProperty("required_status_checks") List<RequiredCheck> requiredStatusChecks) {
      public List<RequiredCheck> requiredStatusChecks() {
        return requiredStatusChecks == null ? List.of() : List.copyOf(requiredStatusChecks);
      }

      @JsonIgnoreProperties(ignoreUnknown = true)
      public record RequiredCheck(
          String context, @JsonProperty("integration_id") Long integrationId) {}
    }
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record CheckRunsResponse(
      @JsonProperty("total_count") int totalCount,
      @JsonProperty("check_runs") List<CheckRun> checkRuns) {
    public List<CheckRun> checkRuns() {
      return checkRuns == null ? List.of() : List.copyOf(checkRuns);
    }

    /**
     * One check run. {@code output} is the run's own report panel — title, summary and how many
     * annotations it carries — read only by the opt-in CI-failure review context (#59); it is text
     * the checked code controls, so every consumer treats it as untrusted. {@code checkSuite} ties
     * a GitHub Actions check run to its workflow run (#1575). {@code startedAt} is GitHub's {@code
     * started_at}, an ISO 8601 instant: when this check run began, which a job that is not run
     * again keeps while its workflow run is started again (#1578). {@code detailsUrl} is the page
     * the app that made the run links it to: a session's, for the bot's own (#1879).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CheckRun(
        long id,
        String name,
        String status,
        String conclusion,
        App app,
        CheckRunOutput output,
        @JsonProperty("check_suite") CheckSuite checkSuite,
        @JsonProperty("started_at") String startedAt,
        @JsonProperty("details_url") String detailsUrl) {

      /**
       * Starts a check run with the id GitHub gave it and nothing else known: no name, no status,
       * no conclusion, as a run that has not completed has none, no app, no output panel, no check
       * suite, no start time and no details page. The name, the status and the conclusion are
       * adjacent strings, so each is set by name. The component names are GitHub's field names.
       */
      public static Builder builder(long id) {
        return new Builder(id);
      }

      /**
       * A builder holding every component of this check run, for a copy that changes some of them.
       * A component added to the record must be added here too, or a copy carries its default.
       */
      public Builder toBuilder() {
        return new Builder(id)
            .name(name)
            .status(status)
            .conclusion(conclusion)
            .app(app)
            .output(output)
            .checkSuite(checkSuite)
            .startedAt(startedAt)
            .detailsUrl(detailsUrl);
      }

      /** Builds a {@link CheckRun} by component name; see {@link CheckRun#builder}. */
      public static final class Builder {
        private final long id;
        private String name;
        private String status;
        private String conclusion;
        private App app;
        private CheckRunOutput output;
        private CheckSuite checkSuite;
        private String startedAt;
        private String detailsUrl;

        private Builder(long id) {
          this.id = id;
        }

        public Builder name(String name) {
          this.name = name;
          return this;
        }

        /** GitHub's word for where the run is: queued, in_progress or completed. */
        public Builder status(String status) {
          this.status = status;
          return this;
        }

        /** GitHub's word for how a completed run ended, such as success or failure. */
        public Builder conclusion(String conclusion) {
          this.conclusion = conclusion;
          return this;
        }

        public Builder app(App app) {
          this.app = app;
          return this;
        }

        /** The run's own report panel (#59). */
        public Builder output(CheckRunOutput output) {
          this.output = output;
          return this;
        }

        /** The check suite that ties a GitHub Actions check run to its workflow run (#1575). */
        public Builder checkSuite(CheckSuite checkSuite) {
          this.checkSuite = checkSuite;
          return this;
        }

        /** GitHub's {@code started_at}, an ISO 8601 instant (#1578). */
        public Builder startedAt(String startedAt) {
          this.startedAt = startedAt;
          return this;
        }

        /** The page the app that made the run links it to (#1879). */
        public Builder detailsUrl(String detailsUrl) {
          this.detailsUrl = detailsUrl;
          return this;
        }

        public CheckRun build() {
          return new CheckRun(
              id, name, status, conclusion, app, output, checkSuite, startedAt, detailsUrl);
        }
      }

      @JsonInclude(JsonInclude.Include.NON_NULL)
      public record CheckSuite(long id) {}

      @JsonInclude(JsonInclude.Include.NON_NULL)
      public record App(@JsonProperty("id") Long id, String slug, String name) {}

      @JsonInclude(JsonInclude.Include.NON_NULL)
      public record CheckRunOutput(
          String title, String summary, @JsonProperty("annotations_count") int annotationsCount) {}
    }
  }

  /** One check-run annotation. Every text field is written by the checked code's CI tooling. */
  @JsonIgnoreProperties(ignoreUnknown = true)
  record Annotation(
      String path,
      @JsonProperty("start_line") Integer startLine,
      @JsonProperty("annotation_level") String annotationLevel,
      String title,
      String message) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record CombinedStatus(
      String state, @JsonProperty("total_count") int totalCount, List<StatusDetail> statuses) {
    public List<StatusDetail> statuses() {
      return statuses == null ? List.of() : List.copyOf(statuses);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StatusDetail(long id, String state, String context, String description) {}
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record CreateCheckRunRequest(
      String name,
      @JsonProperty("head_sha") String headSha,
      String status,
      @JsonProperty("details_url") String detailsUrl) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record UpdateCheckRunRequest(
      String status,
      String conclusion,
      @JsonProperty("completed_at") String completedAt,
      @JsonProperty("details_url") String detailsUrl,
      Output output) {
    /**
     * The check-run output panel. Each field is bounded at its own GitHub limit in the compact
     * constructor — they are not the same number — because GitHub rejects an over-long output with
     * a 422 and the fail-soft update wrapper swallows it, leaving the check run silently stale
     * exactly when the review is largest and the check matters most.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Output(String title, String summary, String text) {

      /**
       * Maximum title length. GitHub's REST reference states no length for {@code output.title}
       * itself; 255 is the limit documented for the sibling {@code output.annotations[].title} and
       * the value the API enforces in practice. A check-run title is a one-line verdict, so a cap
       * here only ever bites on a pathological title.
       */
      static final int MAX_TITLE_LENGTH = 255;

      /** Maximum summary length, per GitHub's documented {@code maxLength} for the field. */
      static final int MAX_SUMMARY_LENGTH = 65_535;

      /** Maximum details-text length, per GitHub's documented {@code maxLength} for the field. */
      static final int MAX_TEXT_LENGTH = 65_535;

      public Output {
        title = CommentBodyLimit.cap(title, MAX_TITLE_LENGTH);
        summary = CommentBodyLimit.cap(summary, MAX_SUMMARY_LENGTH);
        text = CommentBodyLimit.cap(text, MAX_TEXT_LENGTH);
      }
    }
  }

  record CheckRunResponse(long id, @JsonProperty("html_url") String htmlUrl) {}
}
