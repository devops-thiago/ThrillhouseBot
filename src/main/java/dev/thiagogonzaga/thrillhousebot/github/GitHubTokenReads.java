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

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.kohsuke.github.GHArtifact;
import org.kohsuke.github.GHException;
import org.kohsuke.github.GHLabel;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GHWorkflowRun;
import org.kohsuke.github.GitHub;
import org.kohsuke.github.GitHubBuilder;
import org.kohsuke.github.PagedIterator;
import org.kohsuke.github.connector.GitHubConnector;

/**
 * Reads made through hub4j with a token the caller already holds (an installation token, or a
 * dashboard user's access token), so each one has exactly the permissions and repositories of that
 * token.
 *
 * <p>The client is built here with hub4j's own builder: the Quarkiverse GitHub App extension's
 * {@code GitHubClientProvider} only hands out clients for the App and for tokens it mints itself,
 * which reach the whole installation. This goes away once the extension can build a client for a
 * caller's token (<a href="https://github.com/quarkiverse/quarkus-github-app/issues/915">
 * quarkiverse/quarkus-github-app#915</a>).
 *
 * <p>Calls go to {@code thrillhousebot.github.api-url} through {@link GitHubAppConnector}, which
 * gives them the REST clients' failures, one attempt and {@code HTTP_REQUEST_TIMEOUT}. hub4j
 * follows a redirect itself, except that of a download, and takes the next page of a listing from
 * the address GitHub names.
 */
@ApplicationScoped
public class GitHubTokenReads {

  static final int REPOSITORIES_PER_PAGE = 100;

  static final int MAX_REPOSITORY_PAGES = 100;

  /** Higher than {@link #MAX_REPOSITORY_PAGES}: a listing cut off here denies the dashboard. */
  static final int MAX_USER_REPOSITORY_PAGES = 1_000;

  /**
   * Completed runs read for one head SHA. This is a page size, not a page walk: the request is
   * filtered server-side by {@code head_sha}, so it bounds the workflows and re-runs on a SINGLE
   * commit rather than recent repository activity. See {@code PatchCoverageResolver.findArtifactId}
   * for why one page is enough and what exceeding it costs.
   */
  static final int RUNS_PER_PAGE = 30;

  /** Artifacts listed per run; GitHub's maximum page size, so one call covers any real run. */
  static final int ARTIFACTS_PER_PAGE = 100;

  static final int LABELS_PER_PAGE = 100;

  /** Runs of one commit in any state read in one call; GitHub's maximum page size. */
  static final int COMMIT_RUNS_PER_PAGE = 100;

  /** Past this many, every cached repository is dropped: tokens are replaced within the hour. */
  static final int MAX_CACHED_REPOSITORIES = 64;

  private final String apiUrl;
  private final GitHubAppConnector connector;
  private final GitHubTokenRefresh tokenRefresh;
  private final GitHubIdempotentRetry idempotentRetry;
  private final Map<RepositoryKey, ReadRepository> readRepositories = new ConcurrentHashMap<>();

  /** A repository object is bound to the client that read it, so it is kept per caller's token. */
  private record RepositoryKey(String credential, String slug) {}

  /** A repository with the credential its client sends, which a listing under way can replace. */
  private record ReadRepository(GHRepository repository, AtomicReference<String> credential) {}

  /** An open listing with the credential its client sends for each page. */
  private record OpenListing<T>(PagedIterator<T> pages, AtomicReference<String> credential) {}

  /** Opens a listing with a credential; its first page need not be read yet. */
  @FunctionalInterface
  private interface Opening<T> {
    OpenListing<T> with(String credential) throws IOException;
  }

  /** What one listed entry is mapped to. */
  @FunctionalInterface
  private interface Mapping<T, R> {
    R of(T entry) throws IOException;
  }

  /**
   * A listing that keeps the pages it has read, so a repeat asks only for the page that failed
   * (#1849). One walk is one call's, and the retry goes around all of it, so no page has attempts
   * or a credential swap of its own.
   *
   * <p>hub4j's iterator moves on to the next page only once it has read the one it asked for, so it
   * asks for the same page again after a failure. It reads the credential for every request, so the
   * pages after a swap are asked for with the replacement.
   */
  private static final class PagedWalk<T, R> {
    private final Opening<T> opening;
    private final Mapping<T, R> mapping;
    private final List<R> entries = new ArrayList<>();
    private final Set<String> given = new HashSet<>();
    private OpenListing<T> listing;
    private String lastSent;
    private int pagesRead;

    private PagedWalk(Opening<T> opening, Mapping<T, R> mapping) {
      this.opening = opening;
      this.mapping = mapping;
    }

    /**
     * Opens the listing with {@code credential}, or goes on with the one already open. Only a
     * credential this walk was not given before is a swap: a repeat after a wait brings back the
     * one it had, or the caller's, which may be rejected by now. A swap replaces the credential the
     * failed request was sent with and no other, because the client can be shared and another
     * listing may have swapped in a newer one since.
     */
    private void goOnWith(String credential) throws IOException {
      var swapped = given.add(credential);
      if (listing == null) {
        listing = opening.with(credential);
      } else if (swapped) {
        listing.credential().compareAndSet(lastSent, credential);
      }
    }

    /** Whether there is another page, which asking reads. */
    private boolean hasNextPage() {
      lastSent = listing.credential().get();
      return listing.pages().hasNext();
    }

    private void takePage() throws IOException {
      for (var entry : listing.pages().nextPage()) {
        entries.add(mapping.of(entry));
      }
      pagesRead++;
    }
  }

  @Inject
  public GitHubTokenReads(HttpClient httpClient, ThrillhouseConfig config) {
    this(httpClient, config, GitHubTokenRefresh.SHARED, GitHubIdempotentRetry.DEFAULT);
  }

  /** The seam the tests use to record the waits instead of serving them. */
  GitHubTokenReads(
      HttpClient httpClient,
      ThrillhouseConfig config,
      GitHubTokenRefresh tokenRefresh,
      GitHubIdempotentRetry idempotentRetry) {
    this.tokenRefresh = tokenRefresh;
    this.idempotentRetry = idempotentRetry;
    this.apiUrl = config.github().apiUrl();
    this.connector = new GitHubAppConnector(httpClient, config.httpRequestTimeout());
  }

  /** A repository an installation can access; {@code createdAt} is null when GitHub omits it. */
  public record InstallationRepository(long id, String fullName, Instant createdAt) {}

  /** A completed workflow run of one commit; listing its artifacts is one more request. */
  public record WorkflowRun(
      long id, String headSha, String conclusion, Supplier<List<Artifact>> artifactListing) {

    public List<Artifact> artifacts() {
      return artifactListing.get();
    }
  }

  /**
   * One workflow run of a commit in any state, with what telling which run replaced which needs
   * (#1575). {@code event} is GitHub's own name for the event ({@code pull_request_target}),
   * whether or not the client has a constant for it (#1766), and {@link #UNKNOWN_EVENT} when GitHub
   * gave none. {@code succeededOrFailed} is false while the run goes on and for any other
   * conclusion. {@code headRepository} and {@code headBranch} are what the run was started for, the
   * nearest the listing comes to naming a pull request: its {@code pull_requests} are "pull
   * requests that are open with a head_sha or head_branch that matches the workflow run" and "do
   * not necessarily indicate pull requests that triggered the run", and are empty for a fork.
   * {@code startedAt} is when the run last started, in epoch milliseconds: GitHub's {@code
   * run_started_at} is "the start time of the latest run" and "resets on re-run", while the run
   * number stays. {@code createdAt} is GitHub's {@code created_at}, which a run keeps when it is
   * started again; it orders two runs that started at the same moment. Both are zero when not
   * given. The head repository is not given for a run from a fork that has since been deleted.
   */
  public record CommitRun(
      long workflowId,
      String event,
      long runNumber,
      long checkSuiteId,
      boolean completed,
      boolean succeededOrFailed,
      String headRepository,
      String headBranch,
      long startedAt,
      long createdAt) {

    /** What {@code event} holds when GitHub gave none. */
    public static final String UNKNOWN_EVENT = "UNKNOWN";
  }

  /**
   * One uploaded artifact; {@code expired} artifacts have had their bytes deleted by GitHub. Asking
   * where to download it is one more request.
   */
  public record Artifact(long id, String name, boolean expired, Supplier<Optional<URI>> download) {

    /**
     * The short-lived, pre-signed address of the archive, to be fetched without the token; empty
     * when GitHub refused the download or named no address.
     */
    public Optional<URI> downloadLocation() {
      return download.get();
    }
  }

  /** A hub4j call that GitHub answers with a redirect to the bytes. */
  @FunctionalInterface
  private interface Download {
    void start(String credential) throws IOException;
  }

  /**
   * Every repository the installation token can access, healing a rejected credential once. A
   * repeat asks only for the page that failed, and the repeats are counted over the whole listing.
   *
   * @throws IllegalStateException past {@value #MAX_REPOSITORY_PAGES} pages
   */
  public List<InstallationRepository> installationRepositories(String auth) {
    var walk = repositoryWalk(connector);
    return tokenRefresh.retrying(
        "installation repositories",
        auth,
        credential -> allRepositories(credential, walk, MAX_REPOSITORY_PAGES));
  }

  /**
   * Every repository of one installation that the user of this access token can read.
   *
   * @throws IllegalStateException past {@value #MAX_USER_REPOSITORY_PAGES} pages
   */
  public List<InstallationRepository> userInstallationRepositories(
      String auth, long installationId) {
    return allRepositories(
        auth,
        repositoryWalk(connector.forUserInstallation(installationId)),
        MAX_USER_REPOSITORY_PAGES);
  }

  private PagedWalk<GHRepository, InstallationRepository> repositoryWalk(
      GitHubConnector transport) {
    return new PagedWalk<>(
        auth -> {
          var credential = new AtomicReference<>(auth);
          var repositories =
              client(credential, transport)
                  .getInstallation()
                  .listRepositories()
                  .withPageSize(REPOSITORIES_PER_PAGE);
          return new OpenListing<>(repositories.iterator(), credential);
        },
        GitHubTokenReads::installationRepository);
  }

  private static List<InstallationRepository> allRepositories(
      String auth, PagedWalk<GHRepository, InstallationRepository> walk, int maxPages) {
    try {
      walk.goOnWith(auth);
      while (walk.hasNextPage()) {
        if (walk.pagesRead == maxPages) {
          throw new IllegalStateException("GitHub listing exceeded " + maxPages + " pages");
        }
        walk.takePage();
      }
      return walk.entries;
    } catch (IOException | GHException e) {
      throw unreadable(e);
    }
  }

  /**
   * The repository's labels, healing a rejected credential once (#626), in pages of {@value
   * #LABELS_PER_PAGE} up to {@code maxPages}. A repeat asks only for the page that failed. No page
   * has attempts of its own: up to three repeats after a server error are counted over the whole
   * listing, and each of them starts the count of throttle repeats, and the one credential swap,
   * over.
   */
  public List<GitHubLabelClient.Label> repositoryLabels(
      String auth, String owner, String repo, int maxPages) {
    var slug = owner + "/" + repo;
    var walk = labelWalk(slug);
    return idempotentRetry.retrying(
        "labels of " + slug, auth, credential -> labels(credential, walk, maxPages));
  }

  private PagedWalk<GHLabel, GitHubLabelClient.Label> labelWalk(String slug) {
    return new PagedWalk<>(
        auth -> {
          var read = readRepository(auth, slug);
          var labels = read.repository().listLabels().withPageSize(LABELS_PER_PAGE);
          return new OpenListing<>(labels.iterator(), read.credential());
        },
        GitHubTokenReads::label);
  }

  private static List<GitHubLabelClient.Label> labels(
      String auth, PagedWalk<GHLabel, GitHubLabelClient.Label> walk, int maxPages) {
    try {
      walk.goOnWith(auth);
      while (walk.pagesRead < maxPages && walk.hasNextPage()) {
        walk.takePage();
      }
      return walk.entries;
    } catch (IOException | GHException e) {
      throw unreadable(e);
    }
  }

  /**
   * Every label on a pull request or issue, healing a rejected credential once (#626). GitHub
   * returns them all with the issue itself.
   */
  public List<GitHubLabelClient.Label> issueLabels(
      String auth, String owner, String repo, int issueNumber) {
    var slug = owner + "/" + repo;
    return idempotentRetry.retrying(
        "labels of " + slug + "#" + issueNumber,
        auth,
        credential -> {
          try {
            return repository(credential, slug).getIssue(issueNumber).getLabels().stream()
                .map(GitHubTokenReads::label)
                .toList();
          } catch (IOException | GHException e) {
            throw unreadable(e);
          }
        });
  }

  /**
   * The repository, read once per credential: hub4j needs it before it can read anything inside it,
   * which would otherwise double the requests of every such read.
   */
  GHRepository repository(String auth, String slug) throws IOException {
    return readRepository(auth, slug).repository();
  }

  /**
   * The same, with the credential its client sends. Whoever replaces that credential replaces it
   * for every holder of the repository; they all came with the token GitHub has just rejected, and
   * its replacement has the same scope.
   */
  private ReadRepository readRepository(String auth, String slug) throws IOException {
    var key = new RepositoryKey(auth, slug);
    var known = readRepositories.get(key);
    if (known != null) {
      return known;
    }
    var credential = new AtomicReference<>(auth);
    var read = new ReadRepository(client(credential, connector).getRepository(slug), credential);
    if (readRepositories.size() >= MAX_CACHED_REPOSITORIES) {
      readRepositories.clear();
    }
    readRepositories.put(key, read);
    return read;
  }

  /**
   * The short-lived, pre-signed address of one job's log, to be fetched without the token; empty
   * when GitHub refused the download or named no address. For a GitHub Actions check run the job id
   * is the check run's id. Three requests: hub4j has to read the repository and the job first.
   */
  public Optional<URI> jobLogLocation(String auth, String owner, String repo, long jobId) {
    var slug = owner + "/" + repo;
    return downloadLocation(
        "job " + jobId + " log download on " + slug,
        auth,
        credential ->
            client(credential).getRepository(slug).getWorkflowJob(jobId).downloadLogs(_ -> null));
  }

  /**
   * The first page of the completed workflow runs of exactly one commit, healing a rejected
   * credential once (#626). Filtering server-side by {@code head_sha} is what makes an artifact's
   * provenance checkable: it belongs to the revision being reviewed, not to whatever ran most
   * recently on the branch. Two requests: hub4j has to read the repository before it can list its
   * runs.
   */
  public List<WorkflowRun> completedWorkflowRuns(
      String auth, String owner, String repo, String headSha) {
    var slug = owner + "/" + repo;
    return idempotentRetry.retrying(
        "workflow runs of " + headSha + " on " + slug,
        auth,
        credential -> completedRuns(credential, slug, headSha));
  }

  private List<WorkflowRun> completedRuns(String auth, String slug, String headSha) {
    try {
      var runs =
          client(auth)
              .getRepository(slug)
              .queryWorkflowRuns()
              .headSha(headSha)
              .status(GHWorkflowRun.Status.COMPLETED)
              .list()
              .withPageSize(RUNS_PER_PAGE)
              .iterator();
      return firstPage(runs).stream().map(run -> workflowRun(auth, slug, run)).toList();
    } catch (IOException | GHException e) {
      throw unreadable(e);
    }
  }

  /**
   * The newest {@value #COMMIT_RUNS_PER_PAGE} workflow runs of exactly one commit, whatever their
   * state, healing a rejected credential once (#626). A run that replaced another was created after
   * it, so one page holds every replacement of a run it lists, except a run further back that was
   * started again.
   */
  public List<CommitRun> commitWorkflowRuns(
      String auth, String owner, String repo, String headSha) {
    var slug = owner + "/" + repo;
    return idempotentRetry.retrying(
        "all workflow runs of " + headSha + " on " + slug,
        auth,
        credential -> {
          try {
            var runs =
                repository(credential, slug)
                    .queryWorkflowRuns()
                    .headSha(headSha)
                    .list()
                    .withPageSize(COMMIT_RUNS_PER_PAGE)
                    .iterator();
            var commitRuns = new ArrayList<CommitRun>();
            for (GHWorkflowRun run : firstPage(runs)) {
              commitRuns.add(commitRun(run));
            }
            return List.copyOf(commitRuns);
          } catch (IOException | GHException e) {
            throw unreadable(e);
          }
        });
  }

  private static CommitRun commitRun(GHWorkflowRun run) throws IOException {
    var conclusion = run.getConclusion();
    var suite = run.getCheckSuiteUrl().getPath();
    var repository = run.getHeadRepository();
    var started = run.getRunStartedAt();
    var created = run.getCreatedAt();
    return new CommitRun(
        run.getWorkflowId(),
        eventOf(run),
        run.getRunNumber(),
        Long.parseLong(suite.substring(suite.lastIndexOf('/') + 1)),
        run.getStatus() == GHWorkflowRun.Status.COMPLETED,
        conclusion == GHWorkflowRun.Conclusion.SUCCESS
            || conclusion == GHWorkflowRun.Conclusion.FAILURE,
        repository == null ? "" : repository.getFullName(),
        Objects.requireNonNullElse(run.getHeadBranch(), ""),
        started == null ? 0L : started.toEpochMilli(),
        created == null ? 0L : created.toEpochMilli());
  }

  /**
   * The event as GitHub names it. {@code getEvent()} gives a constant instead, and for an event
   * hub4j has none for, {@code pull_request_target} among them, it logs a warning and gives {@code
   * UNKNOWN} (#1766). The run keeps the name in a field no getter returns, and hub4j's own writer,
   * which it names as the one supported way to turn its objects back into JSON, gives it out. No
   * request is made. That JSON is not a fixed format: with the name gone from it every run would
   * read as unknown, and replaced checks would hold approval.
   *
   * <p>The writer follows the run's repository, and what that has cached. A commit or a milestone
   * read through the shared {@link #repository} points back to it, and the listing could then not
   * be read: read those through another object.
   */
  private static String eventOf(GHWorkflowRun run) throws IOException {
    var json = GitHub.getMappingObjectWriter().writeValueAsString(run);
    var event = GitHub.getMappingObjectReader().readTree(json).path("event").asText("");
    return event.isBlank() ? CommitRun.UNKNOWN_EVENT : event;
  }

  private WorkflowRun workflowRun(String auth, String slug, GHWorkflowRun run) {
    var conclusion = run.getConclusion();
    return new WorkflowRun(
        run.getId(),
        run.getHeadSha(),
        conclusion == null ? null : conclusion.toString(),
        () ->
            idempotentRetry.retrying(
                "artifacts of run " + run.getId() + " on " + slug,
                auth,
                credential -> artifacts(auth, credential, slug, run)));
  }

  /** A replacement credential needs the run read again: hub4j binds a run to its client. */
  private List<Artifact> artifacts(
      String listedWith, String credential, String slug, GHWorkflowRun run) {
    try {
      var current =
          credential.equals(listedWith)
              ? run
              : client(credential).getRepository(slug).getWorkflowRun(run.getId());
      return firstPage(current.listArtifacts().withPageSize(ARTIFACTS_PER_PAGE).iterator()).stream()
          .map(artifact -> artifact(credential, slug, artifact))
          .toList();
    } catch (IOException | GHException e) {
      throw unreadable(e);
    }
  }

  private Artifact artifact(String listedWith, String slug, GHArtifact artifact) {
    var id = artifact.getId();
    return new Artifact(
        id,
        artifact.getName(),
        artifact.isExpired(),
        () ->
            downloadLocation(
                "artifact " + id + " download on " + slug,
                listedWith,
                credential -> {
                  var current =
                      credential.equals(listedWith)
                          ? artifact
                          : client(credential).getRepository(slug).getArtifact(id);
                  current.download(_ -> null);
                }));
  }

  /** Where a download redirects to, healing a rejected credential once (#626). */
  private Optional<URI> downloadLocation(String operation, String auth, Download download) {
    try {
      return idempotentRetry.retrying(
          operation, auth, credential -> redirectOf(download, credential));
    } catch (WebApplicationException _) {
      return Optional.empty();
    }
  }

  private static Optional<URI> redirectOf(Download download, String credential) {
    try {
      download.start(credential);
      return Optional.empty();
    } catch (GitHubAppConnector.DownloadRedirect redirect) {
      return redirect.location();
    } catch (IOException | GHException e) {
      throw unreadable(e);
    }
  }

  private GitHub client(String auth) throws IOException {
    return client(new AtomicReference<>(auth), connector);
  }

  /** A client that sends what {@code credential} holds at each request. */
  private GitHub client(AtomicReference<String> credential, GitHubConnector transport)
      throws IOException {
    var builder =
        new GitHubBuilder()
            .withEndpoint(apiUrl)
            .withConnector(transport)
            .withAuthorizationProvider(credential::get);
    FailFastGitHubCustomizer.failFast(builder);
    return builder.build();
  }

  private static InstallationRepository installationRepository(GHRepository repository)
      throws IOException {
    return new InstallationRepository(
        repository.getId(), repository.getFullName(), repository.getCreatedAt());
  }

  private static GitHubLabelClient.Label label(GHLabel label) {
    return new GitHubLabelClient.Label(label.getName(), label.getDescription(), label.getColor());
  }

  private static <T> List<T> firstPage(PagedIterator<T> pages) {
    return pages.hasNext() ? pages.nextPage() : List.of();
  }

  /** An answer hub4j could not read, without the cause: its message can quote the response. */
  static ProcessingException unreadable(Exception e) {
    return new ProcessingException(
        "GitHub App request returned an unreadable answer (" + e.getClass().getSimpleName() + ")");
  }
}
