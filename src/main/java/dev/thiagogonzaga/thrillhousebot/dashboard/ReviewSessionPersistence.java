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
import io.quarkus.hibernate.orm.panache.PanacheQuery;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/** Short-lived DB transactions for review session state — never spans external API calls. */
@ApplicationScoped
public class ReviewSessionPersistence {

  /**
   * The completed prior rounds of a pull request that persisted a response, newest first. Includes
   * {@code completed_degraded} reviews because their findings were still posted (#1372), and for
   * the same reason a review a restart interrupted after it had posted (#1879). Matched by
   * installation and repository id (#1220), so a renamed repository keeps its history and a
   * repository of the same name under another installation never contributes to it.
   */
  private static final String PRIOR_ROUNDS_QUERY =
      "installationId = ?1 and repositoryId = ?2 and prNumber = ?3 and id <> ?4"
          + " and (status in (?5, ?6) or failureCategory = ?7)"
          + " and aiResponseJson is not null order by id desc";

  private final ReviewSessionRepository repository;

  @Inject
  public ReviewSessionPersistence(ReviewSessionRepository repository) {
    this.repository = repository;
  }

  @Transactional
  public void create(ReviewSession session) {
    session.persist();
  }

  /**
   * Returns the persisted AI response of the latest completed review for the same PR, excluding the
   * session currently in progress.
   */
  @Transactional
  public Optional<String> findPreviousAiResponseJson(
      RepoScope scope, int prNumber, long excludeSessionId) {
    return priorRounds(scope, prNumber, excludeSessionId)
        .firstResultOptional()
        .map(ReviewSession::getAiResponseJson);
  }

  /**
   * AI responses of every completed prior review for the PR, newest first. Follow-up analysis needs
   * the full history: a finding answered two rounds ago is absent from the latest response, and
   * with one round of memory it would be rediscovered as new.
   */
  @Transactional
  public List<String> findAllPriorAiResponseJsons(
      RepoScope scope, int prNumber, long excludeSessionId) {
    return priorRounds(scope, prNumber, excludeSessionId).stream()
        .map(ReviewSession::getAiResponseJson)
        .toList();
  }

  /**
   * Head commit SHAs of the same sessions {@link #findAllPriorAiResponseJsons} returns, in the same
   * newest-first order, so the review can tell which commit each prior round reviewed (#932). A
   * session with no recorded SHA contributes {@code null} at its position, keeping the two lists
   * aligned.
   */
  @Transactional
  public List<String> findAllPriorCommitShas(RepoScope scope, int prNumber, long excludeSessionId) {
    return priorRounds(scope, prNumber, excludeSessionId).stream()
        .map(ReviewSession::getCommitSha)
        .toList();
  }

  /**
   * Ids of the same sessions {@link #findAllPriorAiResponseJsons} returns, in the same newest-first
   * order: the order the rounds ran in, which the stored findings are read against (#1437).
   */
  @Transactional
  public List<Long> findAllPriorIds(RepoScope scope, int prNumber, long excludeSessionId) {
    return priorRounds(scope, prNumber, excludeSessionId).stream()
        .map(session -> session.id)
        .toList();
  }

  /**
   * Start times of the same sessions {@link #findAllPriorAiResponseJsons} returns, in the same
   * newest-first order, so a follow-up can tell which prior rounds a comment was written after.
   */
  @Transactional
  public List<Instant> findAllPriorStartTimes(
      RepoScope scope, int prNumber, long excludeSessionId) {
    return priorRounds(scope, prNumber, excludeSessionId).stream()
        .map(ReviewSession::getTimestamp)
        .toList();
  }

  /**
   * End times of the same sessions {@link #findAllPriorAiResponseJsons} returns, in the same
   * newest-first order, so a follow-up can tell what each of them posted (#1916): the start and the
   * stored duration, which is taken once the review is posted. A pull request's reviews run one
   * after the other, so none ended after the next one started, stored or not. A release before
   * v0.10.0 stored the summed time of its model calls, which can be longer than the review. {@code
   * null} for a session with no duration.
   */
  @Transactional
  public List<Instant> findAllPriorEndTimes(RepoScope scope, int prNumber, long excludeSessionId) {
    var starts =
        repository
            .find(
                "installationId = ?1 and repositoryId = ?2 and prNumber = ?3",
                scope.installationId(),
                scope.repositoryId(),
                prNumber)
            .stream()
            .map(ReviewSession::getTimestamp)
            .filter(Objects::nonNull)
            .toList();
    return priorRounds(scope, prNumber, excludeSessionId).stream()
        .map(session -> endOf(session, starts))
        .toList();
  }

  private static Instant endOf(ReviewSession session, List<Instant> starts) {
    var start = session.getTimestamp();
    if (start == null || session.getDurationMs() <= 0) {
      return null;
    }
    var end = start.plusMillis(session.getDurationMs());
    return starts.stream()
        .filter(next -> next.isAfter(start) && next.isBefore(end))
        .min(Comparator.naturalOrder())
        .orElse(end);
  }

  /**
   * When the session {@code sessionId} started, whether or not its response was stored; {@code
   * null} when there is no such session.
   */
  @Transactional
  public Instant findStartTime(long sessionId) {
    return repository.findByIdOptional(sessionId).map(ReviewSession::getTimestamp).orElse(null);
  }

  /**
   * The sessions {@link #PRIOR_ROUNDS_QUERY} selects: what every list of prior rounds is read of.
   */
  private PanacheQuery<ReviewSession> priorRounds(
      RepoScope scope, int prNumber, long excludeSessionId) {
    return repository.find(
        PRIOR_ROUNDS_QUERY,
        scope.installationId(),
        scope.repositoryId(),
        prNumber,
        excludeSessionId,
        ReviewSession.STATUS_COMPLETED,
        ReviewSession.STATUS_COMPLETED_DEGRADED,
        FailureCategory.INTERRUPTED_AFTER_POSTING.wireName());
  }

  /** Loads a managed session by ID and applies updates — safe after the entity becomes detached. */
  @Transactional
  public void update(long sessionId, Consumer<ReviewSession> mutator) {
    var managed = repository.findById(sessionId);
    if (managed == null) {
      return;
    }
    mutator.accept(managed);
  }
}
