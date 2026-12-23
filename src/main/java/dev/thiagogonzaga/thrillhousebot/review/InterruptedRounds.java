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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions;
import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions.Interrupted;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSessionPersistence;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewStart;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Keeps what an interrupted review had already posted from being lost to the next one (#1879).
 *
 * <p>A review stores its result before its first write to the pull request ({@link #storeResult}),
 * and marks its session completed only after the last. When the process stops in between, the
 * session is a failed one, and failed rounds are not read by later reviews: their findings never
 * reached the pull request. Here they may have, and a later review that does not know them could
 * approve over their open threads. So before a review loads its context, {@link #settle} asks
 * GitHub what the pull request's interrupted reviews left there. The bot's own review of that head,
 * or its own comments carrying the findings' keys, are the evidence; the stored result alone is
 * not. What is found there is recorded, and the review then reads it as an earlier round.
 */
@ApplicationScoped
public class InterruptedRounds {

  private static final String ACCEPT = "application/vnd.github+json";
  private static final String PENDING = "PENDING";
  private static final String COMMENTED = "COMMENTED";

  private final ReviewSessionPersistence persistence;
  private final InterruptedSessions sessions;
  private final ReviewListing reviews;
  private final GitHubReviewClient reviewClient;
  private final BotIdentity botIdentity;
  private final ObjectMapper mapper;

  @Inject
  public InterruptedRounds(
      ReviewSessionPersistence persistence,
      InterruptedSessions sessions,
      ReviewListing reviews,
      @RestClient GitHubReviewClient reviewClient,
      BotIdentity botIdentity,
      ObjectMapper mapper) {
    this.persistence = persistence;
    this.sessions = sessions;
    this.reviews = reviews;
    this.reviewClient = reviewClient;
    this.botIdentity = botIdentity;
    this.mapper = mapper;
  }

  /**
   * Stores the session of a review that is about to start.
   *
   * @return {@code false} for the re-run of an interrupted review that is not to run: it had its
   *     re-run, or the pull request was reviewed since. Nothing is stored then
   */
  boolean open(ReviewSession session, ReviewOrchestrator.ReviewRequest request) {
    if (request.rerunOf() == null) {
      session.setStartedBy(request.isManualTrigger() ? ReviewStart.COMMAND : ReviewStart.EVENT);
      persistence.create(session);
      return true;
    }
    if (sessions.claim(session, request.rerunOf())) {
      return true;
    }
    Log.infof(
        "Not running the interrupted review of %s/%s #%d again: the pull request was reviewed"
            + " since",
        request.owner(), request.repo(), request.prNumber());
    return false;
  }

  /**
   * Writes the result the session holds to its row, before any of it is posted. A failed write is
   * logged and the review goes on: only a restart in the middle of its posting would miss the row.
   */
  void storeResult(ReviewSession session) {
    var result = session.getAiResponseJson();
    try {
      persistence.update(session.id, stored -> stored.setAiResponseJson(result));
    } catch (RuntimeException e) {
      Log.warnf(e, "Could not store the result of review session %d before posting it", session.id);
    }
  }

  /**
   * What an interrupted review left on the pull request.
   *
   * @param verdict the state GitHub shows for its review ({@code APPROVED}, {@code
   *     CHANGES_REQUESTED}, {@code COMMENTED} or {@code DISMISSED}), or {@code null} when it posted
   *     none
   */
  record Posted(String verdict) {
    boolean hasVerdict() {
      return verdict != null;
    }
  }

  /** What GitHub lists of the bot's output on a pull request. */
  private record OnGitHub(
      List<GitHubReviewClient.ReviewResponse> reviews,
      List<GitHubReviewClient.PullRequestComment> comments) {}

  /**
   * Settles the pull request's interrupted reviews before {@code request} reads the earlier rounds.
   * GitHub is asked only when there is one. A read that fails fails the review: going on would risk
   * approving over threads it does not know of.
   */
  void settle(String auth, ReviewOrchestrator.ReviewRequest request) {
    var interrupted = sessions.unsettled(request.scope(), request.prNumber());
    if (interrupted.isEmpty()) {
      return;
    }
    var onGitHub = read(auth, request.owner(), request.repo(), request.prNumber());
    interrupted.forEach(session -> settle(session, onGitHub));
  }

  /** Settles one interrupted review no other one followed, and says what it had posted. */
  Posted settle(String auth, Interrupted session) {
    return settle(session, read(auth, session.owner(), session.repo(), session.prNumber()));
  }

  /**
   * What an interrupted review had posted, with nothing recorded: for one that another review
   * followed, which settled it when it started.
   */
  Posted postedBy(String auth, Interrupted session) {
    return new Posted(
        verdictOf(session, read(auth, session.owner(), session.repo(), session.prNumber()))
            .orElse(null));
  }

  private OnGitHub read(String auth, String owner, String repo, int prNumber) {
    return new OnGitHub(
        reviews.list(auth, owner, repo, prNumber),
        reviewClient.listPullRequestComments(auth, ACCEPT, owner, repo, prNumber));
  }

  private Posted settle(Interrupted session, OnGitHub onGitHub) {
    var verdict = verdictOf(session, onGitHub);
    if (verdict.isPresent()) {
      // The whole round is on the pull request, the findings with no thread included. A result that
      // was not stored is recorded as one that was lost, and the next clean round is held for it.
      keep(
          session,
          Optional.ofNullable(session.aiResponseJson()).orElse(SummaryCall.RESULT_NOT_STORED));
      return new Posted(verdict.get());
    }
    var threaded =
        findingsOf(session).stream()
            .filter(finding -> hasThread(finding, onGitHub.comments()))
            .toList();
    if (!threaded.isEmpty()) {
      // Only the findings that got their thread: the others are raised again, and so are this
      // round's judgments of earlier findings, which nobody has read.
      keep(session, mapper.writeValueAsString(ReviewResponse.builder().findings(threaded).build()));
    }
    return new Posted(null);
  }

  private Optional<String> verdictOf(Interrupted session, OnGitHub onGitHub) {
    var until = sessions.nextStart(session).orElse(Instant.MAX);
    return onGitHub.reviews().stream()
        .filter(review -> isVerdictOf(session, until, review))
        .reduce((_, newer) -> newer)
        .map(GitHubReviewClient.ReviewResponse::state);
  }

  private void keep(Interrupted session, String result) {
    sessions.recordPosted(session.id(), result);
    Log.infof(
        "The interrupted review session %d of %s #%d had reached the pull request; its findings"
            + " are read as an earlier round's",
        session.id(), session.repository(), session.prNumber());
  }

  /**
   * Whether {@code review} is the one the interrupted review posted: the bot's, on its head,
   * submitted while it ran. GitHub wraps each inline comment and each reply in a review of its own,
   * {@code COMMENTED} with no body, which is no verdict.
   */
  private boolean isVerdictOf(
      Interrupted session, Instant until, GitHubReviewClient.ReviewResponse review) {
    return review.user() != null
        && botIdentity.matches(review.user().login())
        && !PENDING.equals(review.state())
        && session.commitSha().equalsIgnoreCase(review.commitId())
        && !(COMMENTED.equals(review.state()) && (review.body() == null || review.body().isBlank()))
        && submittedBetween(session.startedAt(), until, review.submittedAt());
  }

  private static boolean submittedBetween(Instant from, Instant until, String submittedAt) {
    if (submittedAt == null) {
      return false;
    }
    try {
      var at = Instant.parse(submittedAt);
      // GitHub gives whole seconds.
      return !at.isBefore(from.truncatedTo(ChronoUnit.SECONDS)) && !at.isAfter(until);
    } catch (DateTimeParseException _) {
      return false;
    }
  }

  private boolean hasThread(
      ReviewResponse.Finding finding, List<GitHubReviewClient.PullRequestComment> comments) {
    return FollowUpAnalyzer.openFindingThread(
            Finding.fromAiResponse(finding), comments, botIdentity)
        .isPresent();
  }

  private List<ReviewResponse.Finding> findingsOf(Interrupted session) {
    if (session.aiResponseJson() == null) {
      return List.of();
    }
    try {
      var stored = mapper.readValue(session.aiResponseJson(), ReviewResponse.class);
      return stored == null ? List.of() : stored.findings();
    } catch (JacksonException e) {
      Log.warnf(
          "The stored result of interrupted review session %d could not be read: %s",
          session.id(), e.getClass().getSimpleName());
      return List.of();
    }
  }
}
