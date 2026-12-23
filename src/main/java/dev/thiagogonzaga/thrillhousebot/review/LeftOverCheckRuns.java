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
package dev.thiagogonzaga.thrillhousebot.review;

import dev.thiagogonzaga.thrillhousebot.LogSafe;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions.Interrupted;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCheckRunClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCheckRunClient.CheckRunsResponse.CheckRun;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import org.eclipse.microprofile.rest.client.inject.RestClient;

/**
 * Concludes the check run a killed review left in progress (#1879). Nothing stores a check run's
 * id, so it is looked for on the head the review was of: the bot's own, not completed, and started
 * before this process, whose own reviews are running.
 */
@ApplicationScoped
class LeftOverCheckRuns {

  static final String TITLE = "Review interrupted by a restart";

  private static final String ACCEPT = "application/vnd.github+json";
  private static final String COMPLETED = "completed";
  private static final InterruptedRounds.Posted NOTHING = new InterruptedRounds.Posted(null);

  private final GitHubCheckRunClient client;
  private final CheckRunManager checkRuns;
  private final ThrillhouseConfig config;

  @Inject
  LeftOverCheckRuns(
      @RestClient GitHubCheckRunClient client,
      CheckRunManager checkRuns,
      ThrillhouseConfig config) {
    this.client = client;
    this.checkRuns = checkRuns;
    this.config = config;
  }

  /**
   * Concludes what is left in progress on {@code session}'s head: its own check run as {@code
   * posted} says the review ended, any other as cancelled. Two pull requests can have one head, so
   * a check run is the session's own only when it links to that session's page; with no {@code
   * DASHBOARD_URL} none does, and an approval then concludes nothing as a success. Nothing is read
   * for a session that never got as far as a head, since its check run is created on one. A check
   * run that cannot be read or concluded, as for a commit a force-push removed, is logged and stops
   * nothing.
   */
  void conclude(
      String auth, Interrupted session, InterruptedRounds.Posted posted, Instant processStart) {
    if (session.commitSha().isBlank()) {
      return;
    }
    try {
      client
          .getAllCheckRuns(auth, ACCEPT, session.owner(), session.repo(), session.commitSha())
          .stream()
          .filter(run -> isLeftOver(run, processStart))
          .forEach(
              run -> conclude(auth, session, isOwn(run, session) ? posted : NOTHING, run.id()));
    } catch (RuntimeException e) {
      Log.warnf(
          "Could not look for a check run left in progress by an interrupted review of %s #%d: %s",
          session.repository(), session.prNumber(), LogSafe.oneLine(e.toString()));
    }
  }

  private void conclude(
      String auth, Interrupted session, InterruptedRounds.Posted posted, long checkRunId) {
    try {
      checkRuns.updateCheckRun(
          new CheckRunManager.CheckRunUpdate(
              auth,
              session.owner(),
              session.repo(),
              checkRunId,
              COMPLETED,
              conclusion(posted),
              TITLE,
              summary(posted),
              null));
      Log.infof(
          "Concluded check run %d, which an interrupted review left in progress on the head of %s"
              + " #%d",
          checkRunId, session.repository(), session.prNumber());
    } catch (RuntimeException e) {
      Log.warnf(
          "Could not conclude check run %d on the head of %s #%d: %s",
          checkRunId, session.repository(), session.prNumber(), LogSafe.oneLine(e.toString()));
    }
  }

  private static boolean isOwn(CheckRun run, Interrupted session) {
    return run.detailsUrl() != null && run.detailsUrl().endsWith("/session/" + session.publicId());
  }

  private boolean isLeftOver(CheckRun run, Instant processStart) {
    return CheckRunManager.CHECK_NAME.equals(run.name())
        && !COMPLETED.equals(run.status())
        && isOwnApp(run.app())
        && startedBefore(run.startedAt(), processStart);
  }

  private boolean isOwnApp(CheckRun.App app) {
    return app != null
        && app.id() != null
        && config.github().appId().strip().equals(app.id().toString());
  }

  private static boolean startedBefore(String startedAt, Instant processStart) {
    if (startedAt == null) {
      return false;
    }
    try {
      return Instant.parse(startedAt).isBefore(processStart);
    } catch (DateTimeParseException _) {
      return false;
    }
  }

  /**
   * An approval and a change request say what the check run would have. A comment does not: whether
   * it fails the check depends on settings and findings read during the review, so the check run
   * ends as cancelled, like that of a review that posted nothing, and lets no merge through.
   */
  private static String conclusion(InterruptedRounds.Posted posted) {
    return switch (posted.verdict()) {
      case "APPROVED" -> "success";
      case "CHANGES_REQUESTED" -> "failure";
      case null, default -> "cancelled";
    };
  }

  private static String summary(InterruptedRounds.Posted posted) {
    return posted.hasVerdict()
        ? "The bot restarted after it had posted this review and before it concluded this check."
            + " The review on the pull request stands. A `/review` comment checks the pull request"
            + " again."
        : "The bot restarted while this review ran. The review is run again once, unless the pull"
            + " request no longer needs it. A `/review` comment reviews it at any time.";
  }
}
