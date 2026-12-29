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

import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.notification.FailureCategory;
import io.quarkus.panache.common.Page;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The stored sessions of reviews a shutdown or a crash interrupted (#1879), and the claim that lets
 * each of them be run again once. Short transactions only; none spans a call to GitHub.
 *
 * <p>The claim is the session row of the re-run itself. Its public id is derived from the public id
 * of the session it repeats, and that column is unique, so the database lets one such row in,
 * whoever asks and however often the process restarts. The row is written before the re-run does
 * any work, so a review that takes the process down with it is not started a third time.
 */
@ApplicationScoped
public class InterruptedSessions {

  private static final String INTERRUPTED = "failureCategory in (?1, ?2)";

  private static final String SAME_PULL_REQUEST =
      "installationId = ?1 and repositoryId = ?2 and prNumber = ?3";

  /**
   * The interrupted sessions of a pull request no later finished round has looked at: a review
   * settles the ones before it when it starts, so those older than the last finished round were.
   */
  private static final String UNSETTLED =
      SAME_PULL_REQUEST
          + " and failureCategory = ?4 and id > (select coalesce(max(r.id), 0) from ReviewSession r"
          + " where r.installationId = ?1 and r.repositoryId = ?2 and r.prNumber = ?3"
          + " and r.status in (?5, ?6)) order by id";

  /** What the row of a review that was interrupted after it had posted says. */
  static final String POSTED_ERROR_MESSAGE =
      "Review interrupted after it had started posting its result (bot restart or crash)";

  private final ReviewSessionRepository repository;

  @Inject
  public InterruptedSessions(ReviewSessionRepository repository) {
    this.repository = repository;
  }

  /**
   * One interrupted session, read out of its transaction.
   *
   * @param commitSha the head it reviewed; blank for a command interrupted before it read one
   * @param startedBy {@link ReviewStart#wireName()}, or {@code null} on a row from before V8
   * @param aiResponseJson the result it had reached, or {@code null}
   */
  public record Interrupted(
      long id,
      String publicId,
      RepoScope scope,
      String repository,
      int prNumber,
      String commitSha,
      Instant startedAt,
      String startedBy,
      String aiResponseJson) {

    static Interrupted of(ReviewSession session) {
      return new Interrupted(
          session.id,
          session.publicId,
          new RepoScope(session.getInstallationId(), session.getRepositoryId()),
          session.repository,
          session.prNumber,
          session.commitSha == null ? "" : session.commitSha,
          session.timestamp,
          session.startedBy,
          session.aiResponseJson);
    }

    public String owner() {
      return repository.substring(0, repository.indexOf('/'));
    }

    public String repo() {
      return repository.substring(repository.indexOf('/') + 1);
    }

    /** Whether this was already the one re-run of an earlier interrupted review. */
    public boolean isRerun() {
      return ReviewStart.RESTART.wireName().equals(startedBy);
    }

    /** Whether someone asked for the review with a command. */
    public boolean byCommand() {
      return ReviewStart.COMMAND.wireName().equals(startedBy);
    }
  }

  /**
   * The sessions interrupted since {@code cutoff}, newest first and at most {@code limit}. Only the
   * category tells them from other failures. A row without its ids or its public id is from before
   * those were stored and is left out.
   */
  @Transactional
  public List<Interrupted> since(Instant cutoff, int limit) {
    return repository
        .find(
            INTERRUPTED
                + " and timestamp >= ?3 and publicId is not null and installationId is not null"
                + " and repositoryId is not null order by id desc",
            FailureCategory.INTERRUPTED_SHUTDOWN.wireName(),
            FailureCategory.INTERRUPTED_AFTER_POSTING.wireName(),
            cutoff)
        .page(Page.ofSize(limit))
        .stream()
        .map(Interrupted::of)
        .toList();
  }

  /** The pull request's interrupted sessions no finished round has settled, oldest first. */
  @Transactional
  public List<Interrupted> unsettled(RepoScope scope, int prNumber) {
    return repository
        .find(
            UNSETTLED,
            scope.installationId(),
            scope.repositoryId(),
            prNumber,
            FailureCategory.INTERRUPTED_SHUTDOWN.wireName(),
            ReviewSession.STATUS_COMPLETED,
            ReviewSession.STATUS_COMPLETED_DEGRADED)
        .stream()
        .map(Interrupted::of)
        .toList();
  }

  /** When the pull request's next review after {@code session} started, if there was one. */
  @Transactional
  public Optional<Instant> nextStart(Interrupted session) {
    return next(session.scope(), session.prNumber(), session.id()).map(next -> next.timestamp);
  }

  /**
   * When the pull request's next review that has ended started, if there was one. One in progress
   * bounds nothing: it is the review that is asking, or it settled {@code session} when it started.
   */
  @Transactional
  public Optional<Instant> nextEndedStart(Interrupted session) {
    return repository
        .find(
            SAME_PULL_REQUEST + " and id > ?4 and status <> ?5 order by id",
            session.scope().installationId(),
            session.scope().repositoryId(),
            session.prNumber(),
            session.id(),
            ReviewSession.STATUS_IN_PROGRESS)
        .firstResultOptional()
        .map(ended -> ended.timestamp);
  }

  /**
   * The public ids of the sessions that review {@code commitSha} in {@code scope}'s repository and
   * were created at or after {@code since}, a time of this host as theirs are.
   */
  @Transactional
  public List<String> createdSince(RepoScope scope, String commitSha, Instant since) {
    return repository
        .find(
            "installationId = ?1 and repositoryId = ?2 and commitSha = ?3 and timestamp >= ?4",
            scope.installationId(),
            scope.repositoryId(),
            commitSha,
            since)
        .stream()
        .map(ReviewSession::getPublicId)
        .toList();
  }

  private Optional<ReviewSession> next(RepoScope scope, int prNumber, long id) {
    return repository
        .find(
            SAME_PULL_REQUEST + " and id > ?4 order by id",
            scope.installationId(),
            scope.repositoryId(),
            prNumber,
            id)
        .firstResultOptional();
  }

  /**
   * Stores {@code rerun} as the one re-run of the session {@code interruptedId} names. Refused when
   * the pull request had any review after that session, which includes an earlier re-run of it.
   *
   * @return whether the re-run may go ahead; it was stored then, and nothing was when not
   */
  @Transactional
  public boolean claim(ReviewSession rerun, String interruptedId) {
    var interrupted = repository.find("publicId", interruptedId).firstResultOptional();
    if (interrupted.isEmpty()
        || next(
                new RepoScope(rerun.getInstallationId(), rerun.getRepositoryId()),
                rerun.prNumber,
                interrupted.get().id)
            .isPresent()) {
      return false;
    }
    rerun.setPublicId(rerunId(interruptedId));
    rerun.setStartedBy(ReviewStart.RESTART);
    repository.persist(rerun);
    return true;
  }

  static String rerunId(String interruptedId) {
    return UUID.nameUUIDFromBytes(("re-run of " + interruptedId).getBytes(StandardCharsets.UTF_8))
        .toString();
  }

  /**
   * Records that the interrupted review had reached the pull request, with the part of its result
   * that did, so every later review reads it as an earlier round. It stays a failed session.
   */
  @Transactional
  public void recordPosted(long id, String aiResponseJson) {
    repository.update(
        "failureCategory = ?1, errorMessage = ?2, aiResponseJson = ?3 where id = ?4",
        FailureCategory.INTERRUPTED_AFTER_POSTING.wireName(),
        POSTED_ERROR_MESSAGE,
        aiResponseJson,
        id);
  }
}
