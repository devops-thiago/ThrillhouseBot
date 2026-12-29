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
package dev.thiagogonzaga.thrillhousebot.dashboard;

import dev.thiagogonzaga.thrillhousebot.review.FindingFeedbackService;
import dev.thiagogonzaga.thrillhousebot.review.ReviewLearningService;
import dev.thiagogonzaga.thrillhousebot.review.ReviewSkipEmitter;
import io.quarkus.hibernate.orm.panache.PanacheQuery;
import io.quarkus.panache.common.Sort;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Path("/api/dashboard")
@Produces(MediaType.APPLICATION_JSON)
@ApplicationScoped
public class DashboardResource {

  /** Upper bound for the {@code size} query parameter on /sessions. */
  static final int MAX_PAGE_SIZE = 100;

  // JPQL field name constants
  private static final String FIELD_TIMESTAMP = "timestamp";
  private static final String FIELD_STATUS = "status";
  private static final String FIELD_MODEL = "model";
  private static final String FIELD_REPOSITORY = "repository";

  // JSON key constants
  private static final String KEY_COST = "cost";
  private static final String KEY_TOTAL_COST = "totalCost";
  private static final String KEY_TOTAL_TOKENS = "totalTokens";
  private static final String KEY_COUNT = "count";
  private static final String KEY_SINCE = "since";
  private static final String KEY_TOTAL_EVENTS = "totalEvents";
  private static final String KEY_REPOSITORIES = "repositories";

  /** Named parameter of the period start in every time-bounded query. */
  private static final String PARAM_SINCE = "since";

  /**
   * Sessions since {@code :since} in the caller's scope; {@code scopeWhere} is {@link
   * RepositoryScope#where} for alias {@code s}. Filtering in the query rather than after it keeps
   * paging, totals and aggregates exact, and a row with no ids never matches (#1220).
   */
  private static String fromInScopeSince(String scopeWhere) {
    return "FROM ReviewSession s WHERE s." + FIELD_TIMESTAMP + " > :since AND " + scopeWhere;
  }

  private static String fromCompletedSince(String scopeWhere) {
    return fromInScopeSince(scopeWhere)
        + " AND s."
        + FIELD_STATUS
        + " IN ('"
        + ReviewSession.STATUS_COMPLETED
        + "', '"
        + ReviewSession.STATUS_COMPLETED_DEGRADED
        + "')";
  }

  /** The by-model columns of {@code /costs}, and the sum its rows are ordered by. */
  private static final String COST_COLUMNS =
      "SUM(s.cost) as "
          + KEY_COST
          + ", SUM(s.inputTokens) as inputTokens, SUM(s.outputTokens) as outputTokens";

  private static final String COST_ORDER = "SUM(s.cost)";

  /** The by-model columns of {@code /tokens}, and the sum its rows are ordered by. */
  private static final String TOKEN_COLUMNS =
      "SUM(s.inputTokens) as inputTokens, SUM(s.outputTokens) as outputTokens, "
          + "SUM(s.inputTokens + s.outputTokens) as "
          + KEY_TOTAL_TOKENS;

  private static final String TOKEN_ORDER = "SUM(s.inputTokens + s.outputTokens)";

  /**
   * The completed sessions since {@code :since} in the caller's scope, one row per model: its
   * count, then {@code columns}, the rows ordered by {@code order} descending.
   */
  private static String byModel(String columns, String order, String scopeWhere) {
    return "SELECT s.model as model, COUNT(s) as "
        + KEY_COUNT
        + ", "
        + columns
        + " "
        + fromCompletedSince(scopeWhere)
        + " GROUP BY s.model ORDER BY "
        + order
        + " DESC";
  }

  private static String summaryTotalCost(String scopeWhere) {
    return "SELECT SUM(s.cost) as " + KEY_TOTAL_COST + " " + fromCompletedSince(scopeWhere);
  }

  // Parameter / cookie name constants
  private static final String PARAM_PERIOD = "period";
  private static final String PARAM_INSTALLATION = "installation";
  private static final String COOKIE_SESSION = "thrillhouse_session";

  // Error message constants
  private static final String KEY_ERROR = "error";
  private static final String MSG_NOT_AUTHENTICATED = "Not authenticated";
  private static final String MSG_SESSION_NOT_FOUND = "Session not found";
  private static final String MSG_REPOSITORY_ACCESS_DENIED = "Repository access denied";

  private final DashboardSessionValidator sessionValidator;
  private final ReviewSessionRepository reviewSessionRepository;
  private final ReviewSkipEmitter reviewSkipEmitter;
  private final FindingFeedbackService findingFeedbackService;
  private final ReviewLearningService reviewLearningService;

  @Inject
  public DashboardResource(
      DashboardSessionValidator sessionValidator,
      ReviewSessionRepository reviewSessionRepository,
      ReviewSkipEmitter reviewSkipEmitter,
      FindingFeedbackService findingFeedbackService,
      ReviewLearningService reviewLearningService) {
    this.sessionValidator = sessionValidator;
    this.reviewSessionRepository = reviewSessionRepository;
    this.reviewSkipEmitter = reviewSkipEmitter;
    this.findingFeedbackService = findingFeedbackService;
    this.reviewLearningService = reviewLearningService;
  }

  boolean isValidSession(String sessionToken) {
    return sessionValidator.isValidSession(sessionToken);
  }

  /**
   * The caller's scope, narrowed to one installation when {@code installation} is given (the
   * dashboard's installation filter); an installation outside the scope narrows to nothing.
   */
  private RepositoryScope scope(String sessionToken, Long installation) {
    return sessionValidator.repositoryScope(sessionToken).only(installation);
  }

  /** The installations the caller may read, for the dashboard's installation filter (#1221). */
  @GET
  @Path("/installations")
  public Response listInstallations(@CookieParam(COOKIE_SESSION) String sessionToken) {
    if (!isValidSession(sessionToken)) {
      return unauthorizedResponse();
    }
    var installations =
        sessionValidator.repositoryScope(sessionToken).sortedInstallations().stream()
            .map(
                i ->
                    Map.<String, Object>of(
                        "id",
                        i.id(),
                        "account",
                        i.account(),
                        KEY_REPOSITORIES,
                        i.repositories().size(),
                        "installationWide",
                        i.installationWide()))
            .toList();
    return Response.ok(Map.of("installations", installations)).build();
  }

  private Response unauthorizedResponse() {
    return Response.status(Response.Status.UNAUTHORIZED)
        .entity(Map.of(KEY_ERROR, MSG_NOT_AUTHENTICATED))
        .build();
  }

  private static Response repositoryDeniedResponse() {
    return Response.status(Response.Status.FORBIDDEN)
        .entity(Map.of(KEY_ERROR, MSG_REPOSITORY_ACCESS_DENIED))
        .build();
  }

  @GET
  @Path("/sessions")
  public Response listSessions(
      @QueryParam("page") @DefaultValue("0") int page,
      @QueryParam("size") @DefaultValue("20") int size,
      @QueryParam("repository") String repository,
      @QueryParam(PARAM_INSTALLATION) Long installation,
      @CookieParam(COOKIE_SESSION) String sessionToken) {
    if (!isValidSession(sessionToken)) {
      return unauthorizedResponse();
    }

    var scope = scope(sessionToken, installation);
    if (repository != null && !repository.isBlank() && !scope.allows(repository)) {
      return repositoryDeniedResponse();
    }
    return sessionsPage(Math.max(page, 0), Math.clamp(size, 1, MAX_PAGE_SIZE), repository, scope);
  }

  /**
   * One page of sessions, newest first, from the caller's accessible repositories only — or from
   * the one requested repository, which the caller has already been checked against.
   */
  private Response sessionsPage(int page, int size, String repository, RepositoryScope scope) {
    Sort newestFirst = Sort.descending(FIELD_TIMESTAMP);
    var params = new HashMap<String, Object>();
    String where;
    if (repository != null && !repository.isBlank()) {
      // Checked against the scope by the caller, so the repository resolves.
      var only = scope.scopeOf(repository).orElseThrow();
      params.put("installationId", only.installationId());
      params.put("repositoryId", only.repositoryId());
      where = "installationId = :installationId AND repositoryId = :repositoryId";
    } else {
      where = scope.where(null, params);
    }
    PanacheQuery<ReviewSession> query = reviewSessionRepository.find(where, newestFirst, params);
    var sessions = query.page(page, size).list();

    var total = query.count();
    var result = new HashMap<String, Object>();
    result.put("sessions", sessions);
    result.put("total", total);
    result.put("page", page);
    result.put("size", size);
    return Response.ok(result).build();
  }

  @GET
  @Path("/sessions/{id}")
  public Response getSession(
      @PathParam("id") long id, @CookieParam(COOKIE_SESSION) String sessionToken) {
    if (!isValidSession(sessionToken)) {
      return unauthorizedResponse();
    }
    var session = reviewSessionRepository.findById(id);
    // A session from a repository the caller cannot read answers exactly like a missing one, so
    // ids do not reveal which other repositories have reviews.
    if (session == null
        || !sessionValidator
            .repositoryScope(sessionToken)
            .allows(session.getInstallationId(), session.getRepositoryId())) {
      return Response.status(Response.Status.NOT_FOUND)
          .entity(Map.of(KEY_ERROR, MSG_SESSION_NOT_FOUND))
          .build();
    }
    return Response.ok(toSessionDetail(session)).build();
  }

  static Map<String, Object> toSessionDetail(ReviewSession session) {
    var detail = new HashMap<String, Object>();
    detail.put("id", session.id);
    detail.put(FIELD_REPOSITORY, session.getRepository());
    detail.put("prNumber", session.getPrNumber());
    detail.put("prTitle", session.getPrTitle());
    detail.put("pullRequestUrl", session.getPullRequestUrl());
    detail.put("commitSha", session.getCommitSha());
    detail.put(FIELD_TIMESTAMP, session.getTimestamp());
    detail.put(FIELD_MODEL, session.getModel());
    detail.put("inputTokens", session.getInputTokens());
    detail.put("outputTokens", session.getOutputTokens());
    detail.put(KEY_COST, session.getCost());
    detail.put("pricingMissing", session.isPricingMissing());
    detail.put("durationMs", session.getDurationMs());
    detail.put("failedModelCalls", session.getFailedModelCalls());
    detail.put("criticalFindings", session.getCriticalFindings());
    detail.put("highFindings", session.getHighFindings());
    detail.put("mediumFindings", session.getMediumFindings());
    detail.put("lowFindings", session.getLowFindings());
    detail.put(FIELD_STATUS, session.getStatus());
    detail.put("startedBy", session.getStartedBy());
    detail.put("failureCategory", session.getFailureCategory());
    detail.put("degradedReasons", session.getDegradedReasons());
    detail.put("errorMessage", session.getErrorMessage());
    detail.put("aiResponseJson", session.getAiResponseJson());
    return detail;
  }

  @GET
  @Path("/costs")
  public Response getCosts(
      @QueryParam(PARAM_PERIOD) @DefaultValue("month") String period,
      @QueryParam(PARAM_INSTALLATION) Long installation,
      @CookieParam(COOKIE_SESSION) String sessionToken) {
    if (!isValidSession(sessionToken)) {
      return unauthorizedResponse();
    }

    var since =
        (switch (period) {
          case "day" -> Instant.now().minus(1, ChronoUnit.DAYS);
          case "week" -> Instant.now().minus(7, ChronoUnit.DAYS);
          case "year" -> Instant.now().minus(365, ChronoUnit.DAYS);
          default -> Instant.now().minus(30, ChronoUnit.DAYS);
        });

    var rows = rowsByModel(sessionToken, installation, since, COST_COLUMNS, COST_ORDER);

    var totalCost =
        rows.stream()
            .mapToDouble(r -> ((Number) r.getOrDefault(KEY_COST, 0.0)).doubleValue())
            .sum();

    return byModelResponse(period, since, KEY_TOTAL_COST, totalCost, rows);
  }

  @GET
  @Path("/tokens")
  public Response getTokens(
      @QueryParam(PARAM_PERIOD) @DefaultValue("month") String period,
      @QueryParam(PARAM_INSTALLATION) Long installation,
      @CookieParam(COOKIE_SESSION) String sessionToken) {
    if (!isValidSession(sessionToken)) {
      return unauthorizedResponse();
    }

    var since =
        (switch (period) {
          case "day" -> Instant.now().minus(1, ChronoUnit.DAYS);
          case "week" -> Instant.now().minus(7, ChronoUnit.DAYS);
          default -> Instant.now().minus(30, ChronoUnit.DAYS);
        });

    var rows = rowsByModel(sessionToken, installation, since, TOKEN_COLUMNS, TOKEN_ORDER);

    var totalTokens =
        rows.stream()
            .mapToLong(r -> ((Number) r.getOrDefault(KEY_TOTAL_TOKENS, 0L)).longValue())
            .sum();

    return byModelResponse(period, since, KEY_TOTAL_TOKENS, totalTokens, rows);
  }

  /** The {@link #byModel} rows of the caller's sessions since {@code since}. */
  private List<Map<String, Object>> rowsByModel(
      String sessionToken, Long installation, Instant since, String columns, String order) {
    var params = new HashMap<String, Object>();
    params.put(PARAM_SINCE, since);
    var where = scope(sessionToken, installation).where("s", params);
    return reviewSessionRepository
        .find(byModel(columns, order, where), params)
        .project(Map.class)
        .list();
  }

  /** The answer of {@code /costs} and {@code /tokens}: the period, its start, a total, the rows. */
  private static Response byModelResponse(
      String period, Instant since, String totalKey, Object total, List<Map<String, Object>> rows) {
    return Response.ok(
            Map.of(
                PARAM_PERIOD,
                period,
                KEY_SINCE,
                since.toString(),
                totalKey,
                total,
                "byModel",
                rows))
        .build();
  }

  /**
   * Aggregated maintainer finding feedback (👍/👎 / reply heuristics) for the learnings pipeline
   * precursor (#324). Optional {@code repository=owner/repo} filters to one repo; otherwise returns
   * all repos ordered by event count. Optional {@code installation} narrows either to one
   * installation.
   */
  @GET
  @Path("/feedback")
  public Response getFeedback(
      @QueryParam("repository") String repository,
      @QueryParam(PARAM_INSTALLATION) Long installation,
      @CookieParam(COOKIE_SESSION) String sessionToken) {
    if (!isValidSession(sessionToken)) {
      return unauthorizedResponse();
    }
    var scope = scope(sessionToken, installation);
    if (repository != null && !repository.isBlank()) {
      var repoScope = scope.scopeOf(repository);
      if (repoScope.isEmpty()) {
        return repositoryDeniedResponse();
      }
      var summary =
          findingFeedbackService.summarize(
              repoScope.get(),
              scope.nameOf(repoScope.get().installationId(), repoScope.get().repositoryId()));
      var recent = findingFeedbackService.listRecent(repoScope.get(), 50);
      return Response.ok(
              Map.of(
                  KEY_REPOSITORIES,
                  List.of(
                      feedbackRow(
                          summary.repository(),
                          summary.usefulCount(),
                          summary.notUsefulCount(),
                          summary.totalEvents())),
                  "recent",
                  recent))
          .build();
    }
    var readable = new HashMap<Long, Set<Long>>();
    scope
        .installations()
        .forEach(
            (id, readableInstallation) ->
                readable.put(id, readableInstallation.repositories().keySet()));
    // One query for every installation, already ordered by total events.
    var rows =
        findingFeedbackService.countsByRepository(readable).entrySet().stream()
            .map(
                e ->
                    feedbackRow(
                        scope.nameOf(e.getKey().installationId(), e.getKey().repositoryId()),
                        e.getValue().usefulCount(),
                        e.getValue().notUsefulCount(),
                        e.getValue().totalEvents()))
            .toList();
    return Response.ok(Map.of(KEY_REPOSITORIES, rows)).build();
  }

  private static Map<String, Object> feedbackRow(
      String repository, long usefulCount, long notUsefulCount, long totalEvents) {
    return Map.of(
        FIELD_REPOSITORY,
        repository,
        "usefulCount",
        usefulCount,
        "notUsefulCount",
        notUsefulCount,
        KEY_TOTAL_EVENTS,
        totalEvents);
  }

  /**
   * The newest review learnings of one repository (#38, at most {@link
   * ReviewLearningService#MAX_AUDIT_ROWS}), retracted ones included, newest first — the audit view:
   * what is remembered, the comment that taught it, and who retracted it. {@code repository} is
   * required and access-checked like {@link #getFeedback}; retraction stays with the {@code
   * /forget} command, which re-checks write access on the repository itself.
   */
  @GET
  @Path("/learnings")
  public Response getLearnings(
      @QueryParam("repository") String repository,
      @QueryParam(PARAM_INSTALLATION) Long installation,
      @CookieParam(COOKIE_SESSION) String sessionToken) {
    if (!isValidSession(sessionToken)) {
      return unauthorizedResponse();
    }
    if (repository == null || repository.isBlank()) {
      return Response.status(Response.Status.BAD_REQUEST)
          .entity(Map.of(KEY_ERROR, "repository is required"))
          .build();
    }
    var normalizedRepository = repository.strip();
    var repoScope = scope(sessionToken, installation).scopeOf(normalizedRepository);
    if (repoScope.isEmpty()) {
      return repositoryDeniedResponse();
    }
    return Response.ok(
            Map.of(
                FIELD_REPOSITORY,
                normalizedRepository,
                "learnings",
                reviewLearningService.listForAudit(
                    repoScope.get(), ReviewLearningService.MAX_AUDIT_ROWS)))
        .build();
  }

  @GET
  @Path("/summary")
  public Response getSummary(
      @QueryParam(PARAM_INSTALLATION) Long installation,
      @CookieParam(COOKIE_SESSION) String sessionToken) {
    if (!isValidSession(sessionToken)) {
      return unauthorizedResponse();
    }

    var since = Instant.now().minus(30, ChronoUnit.DAYS);
    var scope = scope(sessionToken, installation);
    var params = new HashMap<String, Object>();
    params.put(PARAM_SINCE, since);
    var where = scope.where("s", params);

    List<Map<String, Object>> statusRows =
        reviewSessionRepository
            .find(
                "SELECT s.status as status, COUNT(s) as cnt "
                    + fromInScopeSince(where)
                    + " GROUP BY s.status",
                params)
            .project(Map.class)
            .list();
    var statusCounts = extractStatusCounts(statusRows);
    var totalReviews = statusCounts.total();
    var degradedReviews = statusCounts.count(ReviewSession.STATUS_COMPLETED_DEGRADED);
    var completedReviews = statusCounts.count(ReviewSession.STATUS_COMPLETED) + degradedReviews;
    var failedReviews = statusCounts.count(ReviewSession.STATUS_FAILED);
    var supersededReviews = statusCounts.count(ReviewSession.STATUS_SUPERSEDED);
    var skippedReviews = statusCounts.count(ReviewSession.STATUS_SKIPPED);

    var costRow =
        reviewSessionRepository
            .find(summaryTotalCost(where), params)
            .project(Map.class)
            .singleResult();
    var totalCost = extractTotalCost(costRow, KEY_TOTAL_COST);

    var modelRow =
        reviewSessionRepository
            .find(
                "SELECT s.model as model, COUNT(s) as cnt "
                    + fromInScopeSince(where)
                    + " AND s.model IS NOT NULL"
                    + " GROUP BY s.model"
                    + " ORDER BY COUNT(s) DESC",
                params)
            .project(Map.class)
            .firstResult();
    String topModel = extractTopModel(modelRow);

    var summary = new LinkedHashMap<String, Object>();
    summary.put("totalReviews", totalReviews);
    summary.put("completedReviews", completedReviews);
    summary.put("degradedReviews", degradedReviews);
    summary.put("failedReviews", failedReviews);
    summary.put("supersededReviews", supersededReviews);
    summary.put("skippedReviews", skippedReviews);
    summary.put(KEY_TOTAL_COST, totalCost);
    summary.put("topModel", topModel);
    // Skip counters carry no repository, so a login sees them only for installations
    // whose installation-wide views it may see: the account itself, or an
    // organization member (#1221).
    summary.put(
        "skippedReviewsByReason", reviewSkipEmitter.countsByReason(scope.installationWideIds()));
    summary.put(KEY_SINCE, since.toString());
    return Response.ok(summary).build();
  }

  record StatusCounts(long total, Map<String, Long> byStatus) {
    long count(String status) {
      return byStatus.getOrDefault(status, 0L);
    }
  }

  static StatusCounts extractStatusCounts(List<? extends Map<?, ?>> rows) {
    long total = 0L;
    var byStatus = new HashMap<String, Long>();
    for (var row : rows) {
      long count = row.get("cnt") instanceof Number number ? number.longValue() : 0L;
      total += count;
      if (row.get(FIELD_STATUS) instanceof String status) {
        byStatus.merge(status, count, Long::sum);
      }
    }
    return new StatusCounts(total, byStatus);
  }

  static String extractTopModel(Map<?, ?> modelRow) {
    if (modelRow == null) {
      return "N/A";
    }
    var model = modelRow.get(FIELD_MODEL);
    if (model instanceof String modelName && !modelName.isBlank()) {
      return modelName;
    }
    return "N/A";
  }

  static long nullSafeCount(Long count) {
    return count != null ? count : 0L;
  }

  static double extractTotalCost(Map<?, ?> costRow, String key) {
    if (costRow == null) {
      return 0.0;
    }
    var costVal = costRow.get(key);
    if (costVal instanceof Number number) {
      return number.doubleValue();
    }
    return 0.0;
  }
}
