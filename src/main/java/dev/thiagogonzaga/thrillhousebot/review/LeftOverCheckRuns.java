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
import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions;
import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions.Interrupted;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCheckRunClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCheckRunClient.CheckRunsResponse.CheckRun;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.eclipse.microprofile.rest.client.inject.RestClient;

/**
 * Concludes the check run a killed review left in progress (#1879). Nothing stores a check run's
 * id, so it is looked for on the head the review was of: the bot's own, not completed, and with no
 * review of this process behind it.
 */
@ApplicationScoped
class LeftOverCheckRuns {

  static final String TITLE = "Review interrupted by a restart";

  private static final String ACCEPT = "application/vnd.github+json";
  private static final String COMPLETED = "completed";
  private static final String SESSION_PAGE = "/session/";
  private static final InterruptedRounds.Posted NOTHING = new InterruptedRounds.Posted(null);

  private final InterruptedSessions sessions;
  private final GitHubCheckRunClient client;
  private final CheckRunManager checkRuns;
  private final ThrillhouseConfig config;

  @Inject
  LeftOverCheckRuns(
      InterruptedSessions sessions,
      @RestClient GitHubCheckRunClient client,
      CheckRunManager checkRuns,
      ThrillhouseConfig config) {
    this.sessions = sessions;
    this.client = client;
    this.checkRuns = checkRuns;
    this.config = config;
  }

  /**
   * What a pass knows of the start that interrupted the reviews.
   *
   * @param processStart when this process started
   * @param stillToCome the public ids of the other interrupted sessions the start will still look
   *     at
   */
  record Restart(Instant processStart, Set<String> stillToCome) {
    Restart {
      stillToCome = Set.copyOf(stillToCome);
    }
  }

  /**
   * Concludes what is left in progress on {@code session}'s head: its own check run as {@code
   * posted} says the review ended, any other as cancelled. Two pull requests can have one head, so
   * a check run is the session's own only when it links to that session's page; with no {@code
   * DASHBOARD_URL} none does, and an approval then concludes nothing as a success. One that links
   * to a session still to be looked at is left to that session, whichever comes first, and one of a
   * review of this process is never touched ({@link #isRunning}). Nothing is read for a session
   * that never got as far as a head, since its check run is created on one.
   *
   * @return {@code false} when GitHub failed and asking again may do better. A refusal, as for a
   *     commit a force-push removed, is logged and final
   */
  boolean conclude(
      String auth, Interrupted session, InterruptedRounds.Posted posted, Restart restart) {
    if (session.commitSha().isBlank()) {
      return true;
    }
    var where = session.repository() + " #" + session.prNumber();
    List<CheckRun> onHead;
    try {
      onHead = onHeadOf(auth, session);
    } catch (RuntimeException e) {
      return isFinal(e, "look for a check run left in progress on the head of " + where);
    }
    // Asked after the listing: a review stores its session before it creates its check run.
    var ofThisProcess =
        sessions.createdSince(session.scope(), session.commitSha(), restart.processStart());
    var done = true;
    for (var run : onHead) {
      var own = isOwn(run, session);
      if (isInProgress(run)
          && (own
              || !isRunning(run, ofThisProcess, restart.processStart())
                  && restart.stillToCome().stream().noneMatch(id -> linksTo(run, id)))) {
        done &= conclude(auth, session, own ? posted : NOTHING, run.id(), where);
      }
    }
    return done;
  }

  /**
   * When {@code session} created its check run, in GitHub's time: after all the pull request's
   * earlier reviews had posted, and before this one posted anything. Empty when no check run links
   * to the session, which is so with no {@code DASHBOARD_URL}, and when they cannot be read.
   */
  Optional<Instant> startOf(String auth, Interrupted session) {
    if (session.commitSha().isBlank()) {
      return Optional.empty();
    }
    try {
      return onHeadOf(auth, session).stream()
          .filter(run -> isOwn(run, session))
          .map(run -> parsed(run.startedAt()))
          .flatMap(Optional::stream)
          .min(Comparator.naturalOrder());
    } catch (RuntimeException e) {
      Log.warnf(
          "Could not read when the interrupted review of %s #%d created its check run: %s",
          session.repository(), session.prNumber(), LogSafe.oneLine(e.toString()));
      return Optional.empty();
    }
  }

  private List<CheckRun> onHeadOf(String auth, Interrupted session) {
    return client.getNamedCheckRuns(
        auth,
        ACCEPT,
        session.owner(),
        session.repo(),
        session.commitSha(),
        CheckRunManager.CHECK_NAME);
  }

  private boolean conclude(
      String auth,
      Interrupted session,
      InterruptedRounds.Posted posted,
      long checkRunId,
      String where) {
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
          "Concluded check run %d, which an interrupted review left in progress on the head of %s",
          checkRunId, where);
      return true;
    } catch (RuntimeException e) {
      return isFinal(e, "conclude check run " + checkRunId + " on the head of " + where);
    }
  }

  /** Logs a failure, and says whether GitHub refused, so that nothing is left to try. */
  private static boolean isFinal(RuntimeException e, String what) {
    Log.warnf("Could not %s: %s", what, LogSafe.oneLine(e.toString()));
    return InterruptedReviewRerun.refused(e);
  }

  private static boolean isOwn(CheckRun run, Interrupted session) {
    return linksTo(run, session.publicId());
  }

  /**
   * Whether a review of this process is, or may be, behind a check run. The sessions of this
   * process on the head tell: with none, no such review can be, and a link names its session. Only
   * a check run with no link is left to GitHub's time, compared with this host's, and then the one
   * started within {@link InterruptedRounds#CLOCK_DIFFERENCE} of this process's start may be one.
   */
  private static boolean isRunning(CheckRun run, List<String> ofThisProcess, Instant processStart) {
    if (ofThisProcess.isEmpty()) {
      return false;
    }
    return hasLink(run)
        ? ofThisProcess.stream().anyMatch(publicId -> linksTo(run, publicId))
        : parsed(run.startedAt())
            .filter(processStart.minus(InterruptedRounds.CLOCK_DIFFERENCE)::isAfter)
            .isEmpty();
  }

  private static boolean hasLink(CheckRun run) {
    return run.detailsUrl() != null && run.detailsUrl().contains(SESSION_PAGE);
  }

  private static boolean linksTo(CheckRun run, String publicId) {
    return run.detailsUrl() != null && run.detailsUrl().endsWith(SESSION_PAGE + publicId);
  }

  private boolean isInProgress(CheckRun run) {
    return CheckRunManager.CHECK_NAME.equals(run.name())
        && !COMPLETED.equals(run.status())
        && isOwnApp(run.app());
  }

  private boolean isOwnApp(CheckRun.App app) {
    return app != null
        && app.id() != null
        && config.github().appId().strip().equals(app.id().toString());
  }

  private static Optional<Instant> parsed(String time) {
    if (time == null) {
      return Optional.empty();
    }
    try {
      return Optional.of(Instant.parse(time));
    } catch (DateTimeParseException _) {
      return Optional.empty();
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
