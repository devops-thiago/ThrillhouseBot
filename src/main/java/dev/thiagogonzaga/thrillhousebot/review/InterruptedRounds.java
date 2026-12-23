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
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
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
 * or its own comments carrying the findings' keys, are the evidence, and only when they were posted
 * while the interrupted review ran: a finding raised again has the key, and the closed thread, of
 * the round that raised it before. The stored result alone is no evidence. What is found is
 * recorded, and the review then reads it as an earlier round.
 */
@ApplicationScoped
public class InterruptedRounds {

  private static final String ACCEPT = "application/vnd.github+json";
  private static final String PENDING = "PENDING";
  private static final String COMMENTED = "COMMENTED";

  /** How far this host's clock may be from GitHub's where a time of one bounds one of the other. */
  static final Duration CLOCK_DIFFERENCE = Duration.ofMinutes(1);

  /** {@link Posted#verdict} of a review whose body is on the pull request as a comment. */
  static final String REFUSED = "REFUSED";

  private final ReviewSessionPersistence persistence;
  private final InterruptedSessions sessions;
  private final ReviewListing reviews;
  private final GitHubReviewClient reviewClient;
  private final GitHubCommentClient commentClient;
  private final LeftOverCheckRuns checkRuns;
  private final BotIdentity botIdentity;
  private final ObjectMapper mapper;

  @Inject
  public InterruptedRounds(
      ReviewSessionPersistence persistence,
      InterruptedSessions sessions,
      ReviewListing reviews,
      @RestClient GitHubReviewClient reviewClient,
      @RestClient GitHubCommentClient commentClient,
      LeftOverCheckRuns checkRuns,
      BotIdentity botIdentity,
      ObjectMapper mapper) {
    this.persistence = persistence;
    this.sessions = sessions;
    this.reviews = reviews;
    this.reviewClient = reviewClient;
    this.commentClient = commentClient;
    this.checkRuns = checkRuns;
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
   *     CHANGES_REQUESTED}, {@code COMMENTED} or {@code DISMISSED}), {@link
   *     InterruptedRounds#REFUSED} for a review GitHub refused and the bot posted as a comment, or
   *     {@code null} when it posted none
   */
  record Posted(String verdict) {
    boolean hasVerdict() {
      return verdict != null;
    }
  }

  /** What GitHub lists of the bot's output on a pull request. */
  private record OnGitHub(
      List<GitHubReviewClient.ReviewResponse> reviews,
      List<GitHubReviewClient.PullRequestComment> threads,
      List<GitHubCommentClient.IssueComment> conversation) {}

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
    interrupted.forEach(session -> settle(session, whileItRan(auth, session), onGitHub));
  }

  /** Settles one interrupted review no other one followed, and says what it had posted. */
  Posted settle(String auth, Interrupted session) {
    return settle(session, whileItRan(auth, session), read(auth, session));
  }

  /**
   * What an interrupted review had posted, with nothing recorded: for one that another review
   * followed, which settled it when it started.
   */
  Posted postedBy(String auth, Interrupted session) {
    return new Posted(
        verdictOf(session, whileItRan(auth, session), read(auth, session)).orElse(null));
  }

  private OnGitHub read(String auth, Interrupted session) {
    return read(auth, session.owner(), session.repo(), session.prNumber());
  }

  /**
   * Everything the settling is told from. Each of the three calls walks the pages itself, 100
   * entries at a time: {@link ReviewListing#list} keeps the newest 1000 reviews and adds the bot's
   * own approvals from before them, and the two comment lists stop at a short page or after 1000
   * entries.
   */
  private OnGitHub read(String auth, String owner, String repo, int prNumber) {
    return new OnGitHub(
        reviews.list(auth, owner, repo, prNumber),
        reviewClient.listPullRequestComments(auth, ACCEPT, owner, repo, prNumber),
        commentClient.listComments(auth, ACCEPT, owner, repo, prNumber));
  }

  private Posted settle(Interrupted session, Predicate<String> during, OnGitHub onGitHub) {
    var verdict = verdictOf(session, during, onGitHub);
    if (verdict.isPresent()) {
      // The whole round is on the pull request, the findings with no thread included. A result that
      // was not stored is recorded as one that was lost, and the next clean round is held for it.
      keep(
          session,
          Optional.ofNullable(session.aiResponseJson()).orElse(SummaryCall.RESULT_NOT_STORED));
      return new Posted(verdict.get());
    }
    var opened =
        onGitHub.threads().stream()
            .filter(thread -> session.commitSha().equalsIgnoreCase(thread.originalCommitId()))
            .filter(thread -> during.test(thread.createdAt()))
            .toList();
    var threaded =
        findingsOf(session).stream().filter(finding -> hasThread(finding, opened)).toList();
    if (!threaded.isEmpty()) {
      // Only the findings that got their thread: the others are raised again, and so are this
      // round's judgments of earlier findings, which nobody has read.
      keep(session, mapper.writeValueAsString(ReviewResponse.builder().findings(threaded).build()));
    }
    return new Posted(null);
  }

  private Optional<String> verdictOf(
      Interrupted session, Predicate<String> during, OnGitHub onGitHub) {
    var reviewed =
        onGitHub.reviews().stream()
            .filter(review -> isVerdictOn(session.commitSha(), review))
            .filter(review -> during.test(review.submittedAt()))
            .reduce((_, newer) -> newer)
            .map(GitHubReviewClient.ReviewResponse::state);
    return reviewed.isPresent()
            || onGitHub.conversation().stream()
                .noneMatch(comment -> isRefusedReview(comment) && during.test(comment.createdAt()))
        ? reviewed
        : Optional.of(REFUSED);
  }

  /**
   * Whether a time GitHub gives lies in the run of {@code session}. The run opens when GitHub
   * created the session's check run, which no difference between the clocks moves: everything the
   * pull request's earlier reviews posted is from before, an approval once CI turned green
   * included. With no check run that links to the session it opens at the session's own start, a
   * time of this host. It ends when the next review started, also a time of this host, and {@link
   * #CLOCK_DIFFERENCE} is allowed for there.
   */
  private Predicate<String> whileItRan(String auth, Interrupted session) {
    // GitHub gives whole seconds.
    var from =
        checkRuns
            .startOf(auth, session)
            .orElseGet(() -> session.startedAt().truncatedTo(ChronoUnit.SECONDS));
    var until = sessions.nextEndedStart(session).map(start -> start.plus(CLOCK_DIFFERENCE));
    return time -> {
      if (time == null) {
        return false;
      }
      try {
        var at = Instant.parse(time);
        return !at.isBefore(from) && until.filter(at::isAfter).isEmpty();
      } catch (DateTimeParseException _) {
        return false;
      }
    };
  }

  /**
   * Whether {@code comment} is a review body the bot posted as a comment because GitHub refused the
   * review ({@link ReadBackMarkers#isRefusedReview}).
   */
  private boolean isRefusedReview(GitHubCommentClient.IssueComment comment) {
    return comment.user() != null
        && botIdentity.matches(comment.user().login())
        && comment.body() != null
        && ReadBackMarkers.isRefusedReview(comment.body());
  }

  private void keep(Interrupted session, String result) {
    sessions.recordPosted(session.id(), result);
    Log.infof(
        "The interrupted review session %d of %s #%d had reached the pull request; its findings"
            + " are read as an earlier round's",
        session.id(), session.repository(), session.prNumber());
  }

  /**
   * Whether {@code review} is a verdict of the bot's on {@code head}. GitHub wraps each inline
   * comment and each reply in a review of its own, {@code COMMENTED} with no body, which is none.
   */
  private boolean isVerdictOn(String head, GitHubReviewClient.ReviewResponse review) {
    return review.user() != null
        && botIdentity.matches(review.user().login())
        && !PENDING.equals(review.state())
        && head.equalsIgnoreCase(review.commitId())
        && !(COMMENTED.equals(review.state())
            && (review.body() == null || review.body().isBlank()));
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
