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

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubUrls;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Path("/api/auth")
public class AuthResource {

  private static final Logger log = LoggerFactory.getLogger(AuthResource.class);

  private static final SecureRandom SECURE_RANDOM = new SecureRandom();

  // Cookie / path constants
  private static final String COOKIE_OAUTH_STATE = "thrillhouse_oauth_state";
  private static final String COOKIE_SESSION = "thrillhouse_session";
  private static final String PATH_AUTH = "/api/auth";

  /** Where the browser sends the session cookie: every endpoint that reads it is under it. */
  static final String PATH_SESSION = "/api";

  /** Where a login made before the cookie was scoped to {@link #PATH_SESSION} holds it (#330). */
  private static final String PATH_SESSION_BEFORE = "/";

  // Header name constants
  private static final String HEADER_ACCEPT = "Accept";
  private static final String HEADER_AUTHORIZATION = "Authorization";

  // GitHub API path / header value constants
  private static final String GITHUB_PATH_USER = "/user";
  private static final String BEARER_PREFIX = "Bearer ";
  private static final String GITHUB_ACCEPT_VALUE = "application/vnd.github+json";

  // JSON key constants
  private static final String KEY_LOGIN = "login";

  // Error message constants
  private static final String KEY_ERROR = "error";
  private static final String MSG_NOT_AUTHENTICATED = "Not authenticated";
  private static final String MSG_SESSION_EXPIRED = "Session expired";
  private static final String MSG_DASHBOARD_NOT_CONFIGURED = "Dashboard OAuth not configured";
  private static final String MSG_MISSING_CODE = "Missing authorization code";
  private static final String MSG_INVALID_CODE = "Invalid authorization code";
  private static final Pattern OAUTH_CODE_PATTERN = Pattern.compile("[A-Za-z0-9_-]+");
  private static final String MSG_INVALID_STATE = "Invalid state parameter";
  private static final String MSG_AUTH_FAILED = "Authentication failed";
  private static final String MSG_AUTH_FAILED_GITHUB = "Failed to authenticate with GitHub";
  private static final String MSG_ACCESS_DENIED =
      "Access denied — you need read access to a repository where the GitHub App is installed";
  private static final String MSG_ACCESS_UNAVAILABLE =
      "Could not check your access with GitHub. Try again in a moment.";

  private final ThrillhouseConfig config;
  private final DashboardAccessChecker accessChecker;
  private final DashboardSessionStore sessionStore;

  private final ObjectMapper mapper;

  private final HttpClient httpClient;

  /** How often logout's store-failure warning may be logged. */
  static final Duration STORE_FAILURE_WARNING_INTERVAL = Duration.ofSeconds(30);

  /** Logout's store-failure warning, rate-limited so an outage does not flood the log. */
  private final WarningRateLimit storeFailureWarning;

  @Inject
  public AuthResource(
      ThrillhouseConfig config,
      ObjectMapper mapper,
      DashboardAccessChecker accessChecker,
      DashboardSessionStore sessionStore,
      HttpClient httpClient) {
    this(config, mapper, accessChecker, sessionStore, httpClient, System::nanoTime);
  }

  /** Visible for tests: the logout warning's rate limit on a controlled monotonic clock. */
  AuthResource(
      ThrillhouseConfig config,
      ObjectMapper mapper,
      DashboardAccessChecker accessChecker,
      DashboardSessionStore sessionStore,
      HttpClient httpClient,
      LongSupplier nanoClock) {
    this.config = config;
    this.mapper = mapper;
    this.accessChecker = accessChecker;
    this.sessionStore = sessionStore;
    this.httpClient = httpClient;
    this.storeFailureWarning = new WarningRateLimit(STORE_FAILURE_WARNING_INTERVAL, nanoClock);
  }

  @GET
  @Path("/login")
  public Response login() {
    var clientId = config.dashboard().clientId().filter(s -> !s.isBlank()).orElse(null);
    if (clientId == null) {
      return Response.status(Response.Status.SERVICE_UNAVAILABLE)
          .entity(Map.of(KEY_ERROR, MSG_DASHBOARD_NOT_CONFIGURED))
          .build();
    }

    // Generate random state for CSRF protection
    byte[] stateBytes = new byte[32];
    SECURE_RANDOM.nextBytes(stateBytes);
    var state = Base64.getUrlEncoder().withoutPadding().encodeToString(stateBytes);

    var stateCookie =
        new NewCookie.Builder(COOKIE_OAUTH_STATE)
            .value(state)
            .path(PATH_AUTH)
            .httpOnly(true)
            .secure(true)
            .sameSite(NewCookie.SameSite.LAX)
            .maxAge(300)
            .build();

    var redirectUri = config.dashboard().redirectUri();
    var url =
        oauthUrl()
            + "/authorize"
            + "?client_id="
            + urlEncode(clientId)
            + "&redirect_uri="
            + urlEncode(redirectUri)
            + "&scope=read:user,read:org"
            + "&state="
            + urlEncode(state);

    return Response.seeOther(URI.create(url)).cookie(stateCookie).build();
  }

  @GET
  @Path("/callback")
  public Response callback(
      @QueryParam("code") String code,
      @QueryParam("state") String state,
      @CookieParam(COOKIE_OAUTH_STATE) String stateCookie) {
    if (code == null || code.isBlank()) {
      return Response.status(Response.Status.BAD_REQUEST)
          .entity(Map.of(KEY_ERROR, MSG_MISSING_CODE))
          .build();
    }

    // Validate OAuth state parameter to prevent CSRF
    if (state == null || stateCookie == null || !state.equals(stateCookie)) {
      log.warn("OAuth state mismatch — CSRF attempt blocked");
      var clearedCookie =
          new NewCookie.Builder(COOKIE_OAUTH_STATE)
              .value("")
              .path(PATH_AUTH)
              .httpOnly(true)
              .secure(true)
              .sameSite(NewCookie.SameSite.LAX)
              .maxAge(0)
              .build();
      return Response.status(Response.Status.FORBIDDEN)
          .entity(Map.of(KEY_ERROR, MSG_INVALID_STATE))
          .cookie(clearedCookie)
          .build();
    }

    if (!OAUTH_CODE_PATTERN.matcher(code).matches()) {
      return Response.status(Response.Status.BAD_REQUEST)
          .entity(Map.of(KEY_ERROR, MSG_INVALID_CODE))
          .build();
    }

    var clearedStateCookie =
        new NewCookie.Builder(COOKIE_OAUTH_STATE)
            .value("")
            .path(PATH_AUTH)
            .httpOnly(true)
            .secure(true)
            .sameSite(NewCookie.SameSite.LAX)
            .maxAge(0)
            .build();

    var clientId = config.dashboard().clientId().filter(s -> !s.isBlank()).orElse("");
    var clientSecret = config.dashboard().clientSecret().filter(s -> !s.isBlank()).orElse("");

    try {
      var tokenUrl = oauthUrl() + "/access_token";
      String body = buildTokenExchangeBody(clientId, clientSecret, code);

      var request =
          HttpRequest.newBuilder()
              .uri(URI.create(tokenUrl))
              .header(HEADER_ACCEPT, "application/json")
              .header("Content-Type", "application/x-www-form-urlencoded")
              .timeout(config.httpRequestTimeout())
              .POST(HttpRequest.BodyPublishers.ofString(body))
              .build();

      var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
      var tokenData = mapper.readValue(response.body(), Map.class);
      var accessToken = (String) tokenData.get("access_token");

      if (accessToken == null) {
        log.error("Failed to get access token");
        return Response.status(Response.Status.UNAUTHORIZED)
            .entity(Map.of(KEY_ERROR, MSG_AUTH_FAILED_GITHUB))
            .cookie(clearedStateCookie)
            .build();
      }

      var userRequest =
          HttpRequest.newBuilder()
              .uri(URI.create(githubApiUrl() + GITHUB_PATH_USER))
              .header(HEADER_AUTHORIZATION, BEARER_PREFIX + accessToken)
              .header(HEADER_ACCEPT, GITHUB_ACCEPT_VALUE)
              .timeout(config.httpRequestTimeout())
              .GET()
              .build();

      var userResponse = httpClient.send(userRequest, HttpResponse.BodyHandlers.ofString());
      if (userResponse.statusCode() != 200) {
        log.error("Failed to verify user token: HTTP {}", userResponse.statusCode());
        return Response.status(Response.Status.UNAUTHORIZED)
            .entity(Map.of(KEY_ERROR, MSG_AUTH_FAILED_GITHUB))
            .cookie(clearedStateCookie)
            .build();
      }
      var userData = mapper.readValue(userResponse.body(), Map.class);
      var login = (String) userData.get(KEY_LOGIN);
      if (login == null || login.isBlank()) {
        return Response.status(Response.Status.UNAUTHORIZED)
            .entity(Map.of(KEY_ERROR, MSG_AUTH_FAILED_GITHUB))
            .cookie(clearedStateCookie)
            .build();
      }

      var denial = denialResponse(accessChecker.checkAccess(login, accessToken));
      if (denial.isPresent()) {
        return denial.get().cookie(clearedStateCookie).build();
      }

      String avatarUrl = userData.get("avatar_url") instanceof String url ? url : null;
      var nameValue = userData.get("name");
      String displayName = nameValue instanceof String name && !name.isBlank() ? name : login;
      var sessionId = sessionStore.createSession(login, accessToken, avatarUrl, displayName);

      return Response.seeOther(URI.create("/dashboard/overview/"))
          .cookie(
              clearedSessionCookie(PATH_SESSION_BEFORE),
              sessionCookie(sessionId, PATH_SESSION, DashboardSessionStore.SESSION_MAX_AGE_SECONDS))
          .cookie(clearedStateCookie)
          .build();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.error("OAuth callback interrupted", e);
      throw new AuthException("OAuth callback interrupted", e);
    } catch (IOException | JacksonException e) {
      log.error("OAuth callback failed", e);
      return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
          .entity(Map.of(KEY_ERROR, MSG_AUTH_FAILED))
          .cookie(clearedStateCookie)
          .build();
    }
  }

  @GET
  @Path("/me")
  @Produces(MediaType.APPLICATION_JSON)
  public Response me(@CookieParam(COOKIE_SESSION) String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      return Response.status(Response.Status.UNAUTHORIZED)
          .entity(Map.of(KEY_ERROR, MSG_NOT_AUTHENTICATED))
          .build();
    }

    var session = sessionStore.findSession(sessionId);
    if (session.isEmpty()) {
      return Response.status(Response.Status.UNAUTHORIZED)
          .entity(Map.of(KEY_ERROR, MSG_SESSION_EXPIRED))
          .build();
    }

    var user = session.get();
    var denial = sessionDenial(sessionId, user);
    if (denial.isPresent()) {
      return denial.get().build();
    }

    return Response.ok(
            Map.of(KEY_LOGIN, user.login(), "avatarUrl", user.avatarUrl(), "name", user.name()))
        .build();
  }

  /**
   * The access check of an existing session, with the login's own token. A token GitHub rejects
   * (expired or revoked) ends the session through {@link DashboardSessionStore#endRejected} and
   * answers 401, so the dashboard asks the user to sign in again — never the store-failure 503,
   * because the token is dead whatever the database did. When the row cannot be deleted at that
   * moment:
   *
   * <ul>
   *   <li>access is refused on every path that saw the rejection: REST answers 401, and the socket
   *       closes at its access re-check;
   *   <li>on the same replica, the session's other sockets stop receiving events at once;
   *   <li>the row stays until a later check of that session deletes it, or until it expires and is
   *       purged. There is no automatic retry;
   *   <li>another replica learns of the rejection only when its own cached answer from GitHub
   *       expires: within {@link DashboardAccessChecker#SCOPE_CACHE_TTL} (5 min), or, while GitHub
   *       cannot be reached, up to {@link DashboardAccessChecker#STALE_SCOPE_LIMIT} (30 min) after
   *       GitHub last answered plus one {@link DashboardAccessChecker#RETRY_AFTER_ERROR} (1 min),
   *       so 31 min at most. That is the same bound as for detecting a revoked token at all.
   * </ul>
   */
  private Optional<Response.ResponseBuilder> sessionDenial(
      String sessionId, DashboardSessionStore.DashboardSession session) {
    var decision = accessChecker.checkAccess(session.login(), session.accessToken());
    if (decision == DashboardAccessChecker.AccessDecision.TOKEN_REJECTED) {
      sessionStore.endRejected(sessionId);
    }
    return denialResponse(decision);
  }

  /**
   * Maps an access decision to a denial response, or empty when access is granted. Fails closed: a
   * login that may read nothing gets 403, a rejected token 401, and an unanswered check 503; none
   * of them is ever an implicit grant.
   */
  private Optional<Response.ResponseBuilder> denialResponse(
      DashboardAccessChecker.AccessDecision decision) {
    return switch (decision) {
      case ALLOWED -> Optional.empty();
      case DENIED ->
          Optional.of(
              Response.status(Response.Status.FORBIDDEN)
                  .entity(Map.of(KEY_ERROR, MSG_ACCESS_DENIED)));
      case TOKEN_REJECTED ->
          Optional.of(
              Response.status(Response.Status.UNAUTHORIZED)
                  .entity(Map.of(KEY_ERROR, MSG_SESSION_EXPIRED)));
      case UNAVAILABLE ->
          Optional.of(
              Response.status(Response.Status.SERVICE_UNAVAILABLE)
                  .entity(Map.of(KEY_ERROR, MSG_ACCESS_UNAVAILABLE)));
    };
  }

  /**
   * Issues the single-use ticket the dashboard's WebSocket presents in its query string (#1223).
   * Requires the same session and access check as {@code /me}; the ticket expires after {@link
   * DashboardSessionStore#SOCKET_TICKET_TTL} and is never cached.
   */
  @POST
  @Path("/socket-ticket")
  @Produces(MediaType.APPLICATION_JSON)
  public Response socketTicket(@CookieParam(COOKIE_SESSION) String sessionId) {
    var session = sessionStore.findSession(sessionId);
    if (session.isEmpty()) {
      return Response.status(Response.Status.UNAUTHORIZED)
          .entity(Map.of(KEY_ERROR, MSG_NOT_AUTHENTICATED))
          .build();
    }
    var denial = sessionDenial(sessionId, session.get());
    if (denial.isPresent()) {
      return denial.get().build();
    }
    return Response.ok(Map.of("ticket", sessionStore.issueSocketTicket(sessionId)))
        .header("Cache-Control", "no-store")
        .build();
  }

  /**
   * Ends the session: the row is deleted, the GitHub token is revoked (best effort) and the cookie
   * is cleared. The store is always invalidated, even when reading it for the token failed, and
   * when either call fails the answer is the store-failure 503 ({@link
   * DashboardSessionStoreExceptionMapper#serviceUnavailable()}) plus the cleared cookie, so the
   * browser forgets the session whatever the database did. Residual cases: when the database was
   * down during logout, the row stays valid until it expires and the GitHub token is not revoked,
   * and a live connection already open for that session, such as another tab, keeps receiving
   * events once the database answers, until the session expires or that tab reloads. The browser no
   * longer has the cookie (see docs/SECURITY_MODEL.md).
   */
  @POST
  @Path("/logout")
  public Response logout(@CookieParam(COOKIE_SESSION) String sessionId) {
    DashboardSessionStoreException storeFailure = null;
    var lookupFailed = false;
    var deleteFailed = false;
    try {
      sessionStore
          .findSession(sessionId)
          .ifPresent(session -> revokeGitHubToken(session.accessToken()));
    } catch (DashboardSessionStoreException e) {
      storeFailure = e;
      lookupFailed = true;
    }
    try {
      sessionStore.invalidate(sessionId);
    } catch (DashboardSessionStoreException e) {
      deleteFailed = true;
      if (storeFailure != null) {
        storeFailure.addSuppressed(e);
      } else {
        storeFailure = e;
      }
    }
    if (storeFailure != null) {
      // No session id in the warning, and no exception message (a JDBC message can carry bound
      // values); the full throwable goes to DEBUG only.
      var row =
          deleteFailed ? "the session row stays valid until it expires" : "the row was deleted";
      var token =
          lookupFailed
              ? "the GitHub token was not revoked"
              : "the GitHub token was revoked if the session existed";
      if (storeFailureWarning.allow()) {
        log.warn("Logout could not reach the dashboard session store; {}, and {}", row, token);
      }
      log.debug("Logout could not reach the dashboard session store.", storeFailure);
      return DashboardSessionStoreExceptionMapper.serviceUnavailable()
          .cookie(clearedSessionCookies())
          .build();
    }
    return Response.noContent().cookie(clearedSessionCookies()).build();
  }

  /**
   * Best-effort revocation of the GitHub OAuth token, so a token captured before logout cannot
   * outlive the dashboard session. Logout must succeed even when GitHub is unreachable.
   */
  private void revokeGitHubToken(String accessToken) {
    var clientId = config.dashboard().clientId().filter(s -> !s.isBlank()).orElse(null);
    var clientSecret = config.dashboard().clientSecret().filter(s -> !s.isBlank()).orElse(null);
    if (clientId == null || clientSecret == null || accessToken == null || accessToken.isBlank()) {
      return;
    }
    try {
      var credentials =
          Base64.getEncoder()
              .encodeToString((clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
      var body = mapper.writeValueAsString(Map.of("access_token", accessToken));
      var request =
          HttpRequest.newBuilder()
              .uri(URI.create(githubApiUrl() + "/applications/" + urlEncode(clientId) + "/token"))
              .header(HEADER_AUTHORIZATION, "Basic " + credentials)
              .header(HEADER_ACCEPT, GITHUB_ACCEPT_VALUE)
              .header("Content-Type", "application/json")
              .timeout(config.httpRequestTimeout())
              .method("DELETE", HttpRequest.BodyPublishers.ofString(body))
              .build();
      var response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
      if (response.statusCode() != 204) {
        log.warn("GitHub token revocation returned HTTP {}", response.statusCode());
      }
    } catch (IOException | RuntimeException e) {
      log.warn("GitHub token revocation failed", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.warn("GitHub token revocation interrupted", e);
    }
  }

  static String buildTokenExchangeBody(String clientId, String clientSecret, String code) {
    return formField("client_id", clientId)
        + "&"
        + formField("client_secret", clientSecret)
        + "&"
        + formField("code", code);
  }

  private static String urlEncode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String formField(String name, String value) {
    return urlEncode(name) + "=" + urlEncode(value);
  }

  /**
   * What makes the browser forget the session cookie. A browser keeps one cookie per path, and
   * sends both when both match, so the one an earlier login holds is cleared with the current one.
   */
  private static NewCookie[] clearedSessionCookies() {
    return new NewCookie[] {
      clearedSessionCookie(PATH_SESSION_BEFORE), clearedSessionCookie(PATH_SESSION)
    };
  }

  private static NewCookie clearedSessionCookie(String path) {
    return sessionCookie("", path, 0);
  }

  private static NewCookie sessionCookie(String value, String path, int maxAge) {
    return new NewCookie.Builder(COOKIE_SESSION)
        .value(value)
        .path(path)
        .httpOnly(true)
        .secure(true)
        .sameSite(NewCookie.SameSite.LAX)
        .maxAge(maxAge)
        .build();
  }

  /** The GitHub REST API base URL: api.github.com, or a GitHub Enterprise Server's /api/v3. */
  private String githubApiUrl() {
    return GitHubUrls.withoutTrailingSlash(config.github().apiUrl());
  }

  /** GitHub's OAuth endpoints: {@code GITHUB_OAUTH_URL}, or {@code GITHUB_URL}'s /login/oauth. */
  private String oauthUrl() {
    return config
        .dashboard()
        .oauthUrl()
        .filter(url -> !url.isBlank())
        .map(GitHubUrls::withoutTrailingSlash)
        .orElseGet(
            () -> GitHubUrls.withoutTrailingSlash(config.github().webUrl()) + "/login/oauth");
  }
}
