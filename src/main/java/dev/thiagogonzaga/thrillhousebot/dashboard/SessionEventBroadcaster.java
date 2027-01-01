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

import com.fasterxml.jackson.annotation.JsonIgnore;
import dev.thiagogonzaga.thrillhousebot.notification.FailureCategory;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.websocket.CloseReason;
import jakarta.websocket.Session;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@ApplicationScoped
public final class SessionEventBroadcaster {

  private static final Logger log = LoggerFactory.getLogger(SessionEventBroadcaster.class);
  private static final String KEY_STATUS = "status";
  private static final String STATUS_IN_PROGRESS = "in_progress";
  private static final String KEY_ATTEMPT = "attempt";
  private static final String KEY_REASON = "reason";
  private static final String KEY_DURATION_MS = "durationMs";
  private static final int MAX_BUFFERED_EVENTS_PER_SESSION = 500;
  static final Duration MAX_SESSION_BUFFER_AGE = Duration.ofHours(1);

  private Clock clock = Clock.systemUTC();

  /**
   * Decides, per connection, whether a review event of one repository may be sent to it, by the
   * installation and repository id the review was stored under (#1220), never by name. Fixed when
   * the connection opens from the dashboard login's {@link RepositoryScope}, so a broadcast never
   * waits on a GitHub call.
   */
  @FunctionalInterface
  public interface RepositoryReader {
    boolean canRead(Long installationId, Long repositoryId);

    /**
     * Re-resolves what the connection may read, off the broadcast path (#1221), and answers whether
     * it may still read anything. A reader fixed at open never changes.
     */
    default boolean refresh() {
      return true;
    }
  }

  /** Each open dashboard connection with the repositories it may receive events for. */
  private final ConcurrentHashMap<Session, RepositoryReader> sessions = new ConcurrentHashMap<>();

  private final ConcurrentHashMap<Long, SessionState> sessionStateById = new ConcurrentHashMap<>();

  private final ObjectMapper mapper;

  @Inject
  public SessionEventBroadcaster(ObjectMapper mapper) {
    this.mapper = mapper;
  }

  public void addSession(Session session, RepositoryReader reader) {
    sessions.put(session, reader);
    replayActiveSessions(session, reader);
    log.debug("WebSocket client connected (total: {})", sessions.size());
  }

  /**
   * Re-resolves every open connection's access and closes the ones that lost it, so a login whose
   * access was removed stops receiving events once its cached scope expires. Runs on a worker
   * thread, never the broadcast path, since a reader may ask GitHub.
   */
  public void refreshReaders() {
    sessions.forEach(
        (session, reader) -> {
          if (!reader.refresh()) {
            sessions.remove(session);
            closeQuietly(session);
          }
        });
  }

  private static void closeQuietly(Session session) {
    try {
      session.close(new CloseReason(CloseReason.CloseCodes.VIOLATED_POLICY, "Access ended"));
    } catch (IOException | RuntimeException e) {
      log.debug("Failed to close a WebSocket whose access ended", e);
    }
  }

  public void removeSession(Session session) {
    sessions.remove(session);
    log.debug("WebSocket client disconnected (total: {})", sessions.size());
  }

  public void broadcast(SessionEvent event) {
    var json = serialize(event);
    if (json == null) {
      return;
    }

    bufferEvent(event, json);

    if (sessions.isEmpty()) {
      return;
    }

    sendTextTo(reader -> reader.canRead(event.installationId(), event.repositoryId()), json);
  }

  /** Application-level heartbeat for connected dashboard clients. */
  public void sendKeepAlive() {
    if (sessions.isEmpty()) {
      return;
    }
    // The keep-alive carries no review data, so every connection gets it.
    sendTextTo(reader -> true, "{\"type\":\"keepalive\"}");
  }

  /** Evicts replay buffers for sessions with no recent activity and no terminal event. */
  public void evictStaleSessionBuffers() {
    var cutoff = Instant.now(clock).minus(MAX_SESSION_BUFFER_AGE);
    sessionStateById
        .entrySet()
        .removeIf(entry -> entry.getValue().lastActivityAt().isBefore(cutoff));
  }

  private String serialize(SessionEvent event) {
    try {
      return mapper.writeValueAsString(event);
    } catch (JacksonException e) {
      log.error("Failed to serialize session event", e);
      return null;
    }
  }

  private void bufferEvent(SessionEvent event, String json) {
    if (!event.type().startsWith("review.")) {
      return;
    }

    Instant now = Instant.now(clock);
    // A usage report is sent from the thread that saved it (#66), so it can land after its review
    // ended; it updates a review still buffered and never brings back one that ended.
    var state =
        SessionEvent.TYPE_PROGRESS.equals(event.type())
            ? sessionStateById.get(event.sessionId())
            : sessionStateById.computeIfAbsent(
                event.sessionId(),
                id -> new SessionState(now, event.installationId(), event.repositoryId()));
    if (state == null) {
      return;
    }
    state.add(event.type(), json, now, MAX_BUFFERED_EVENTS_PER_SESSION);

    if (isTerminalReviewEvent(event.type())) {
      sessionStateById.remove(event.sessionId());
    }
  }

  private static boolean isTerminalReviewEvent(String eventType) {
    return SessionEvent.TYPE_COMPLETED.equals(eventType)
        || SessionEvent.TYPE_FAILED.equals(eventType)
        || SessionEvent.TYPE_SUPERSEDED.equals(eventType)
        || SessionEvent.TYPE_SKIPPED.equals(eventType);
  }

  private void replayActiveSessions(Session wsSession, RepositoryReader reader) {
    if (!wsSession.isOpen()) {
      return;
    }

    for (var state : sessionStateById.values()) {
      if (reader.canRead(state.installationId, state.repositoryId)) {
        state.replayIfActive(json -> sendText(wsSession, json));
      }
    }
  }

  /** Sends {@code json} to every open connection whose reader passes {@code recipient}. */
  private void sendTextTo(Predicate<RepositoryReader> recipient, String json) {
    sessions
        .entrySet()
        .removeIf(
            entry -> {
              var session = entry.getKey();
              if (!session.isOpen()) {
                return true;
              }
              if (recipient.test(entry.getValue())) {
                sendText(session, json);
              }
              return false;
            });
  }

  private void sendText(Session session, String json) {
    session
        .getAsyncRemote()
        .sendText(
            json,
            result -> {
              if (result.getException() != null) {
                log.debug("Failed to send WS message: {}", result.getException().getMessage());
              }
            });
  }

  public int getConnectedCount() {
    return sessions.size();
  }

  /** Pins activity timestamps and the eviction cutoff to a deterministic clock for tests. */
  void setClock(Clock clock) {
    this.clock = clock;
  }

  /** Seeds replay buffer state for tests without exposing the backing map. */
  void seedReplayState(
      long sessionId,
      Long installationId,
      Long repositoryId,
      String latestEventType,
      Instant lastActivityAt,
      List<String> bufferedEventJson,
      String latestStreamJson) {
    var state = new SessionState(lastActivityAt, installationId, repositoryId);
    state.seed(latestEventType, bufferedEventJson, latestStreamJson);
    sessionStateById.put(sessionId, state);
  }

  /** Visible for tests that assert replay buffer lifecycle. */
  int replayStateCount() {
    return sessionStateById.size();
  }

  /**
   * Per-session replay state tracked while a review is in progress. The review's thread, its
   * batches' threads and the thread that saves a call's usage all record into it, and a connecting
   * client replays it, so every field is read and written under {@link #lock}.
   */
  private static final class SessionState {
    private final Object lock = new Object();
    private final Deque<String> buffer = new ArrayDeque<>();
    final Long installationId;
    final Long repositoryId;
    private String latestEventType;
    private Instant lastActivityAt;
    private String latestStreamJson;
    private String latestReasoningJson;

    SessionState(Instant createdAt, Long installationId, Long repositoryId) {
      this.lastActivityAt = createdAt;
      this.installationId = installationId;
      this.repositoryId = repositoryId;
    }

    void add(String type, String json, Instant now, int maxSize) {
      synchronized (lock) {
        latestEventType = type;
        lastActivityAt = now;
        // Each stream event carries the text's tail, so only the latest of each is kept.
        if (SessionEvent.TYPE_STREAM.equals(type)) {
          latestStreamJson = json;
          return;
        }
        if (SessionEvent.TYPE_REASONING.equals(type)) {
          latestReasoningJson = json;
          return;
        }
        if (SessionEvent.TYPE_RETRY.equals(type) || SessionEvent.TYPE_STREAM_FAILED.equals(type)) {
          latestStreamJson = null;
          latestReasoningJson = null;
        }
        buffer.addLast(json);
        while (buffer.size() > maxSize) {
          buffer.removeFirst();
        }
      }
    }

    /** Replays the buffered events, then the latest reasoning and output, unless it has ended. */
    void replayIfActive(Consumer<String> send) {
      synchronized (lock) {
        if (latestEventType == null || isTerminalReviewEvent(latestEventType)) {
          return;
        }
        buffer.forEach(send);
        if (latestReasoningJson != null) {
          send.accept(latestReasoningJson);
        }
        if (latestStreamJson != null) {
          send.accept(latestStreamJson);
        }
      }
    }

    Instant lastActivityAt() {
      synchronized (lock) {
        return lastActivityAt;
      }
    }

    void seed(String latestEventType, List<String> events, String latestStreamJson) {
      synchronized (lock) {
        this.latestEventType = latestEventType;
        this.latestStreamJson = latestStreamJson;
        buffer.addAll(events);
      }
    }
  }

  /** Events broadcast to WebSocket clients. */
  @RegisterForReflection
  public record SessionEvent(
      String type, // review.started, review.phase, review.stream, review.reasoning, ...
      long sessionId,
      @JsonIgnore Long installationId,
      @JsonIgnore Long repositoryId,
      String repository,
      int prNumber,
      String prTitle,
      String commitSha,
      String timestamp,
      Map<String, Object> data) {
    public static final String TYPE_PHASE = "review.phase";
    public static final String TYPE_STREAM = "review.stream";
    public static final String TYPE_REASONING = "review.reasoning";
    public static final String TYPE_PROGRESS = "review.progress";
    public static final String TYPE_RETRY = "review.retry";
    public static final String TYPE_STREAM_FAILED = "review.stream.failed";
    public static final String TYPE_COMPLETED = "review.completed";
    public static final String TYPE_FAILED = "review.failed";
    public static final String TYPE_SUPERSEDED = "review.superseded";
    public static final String TYPE_SKIPPED = "review.skipped";

    /**
     * The step a review is on, in the order a review takes them (#66). A multi-call review checks
     * each batch's findings as the batch finishes, so it reports its batches under {@link #REVIEW}
     * and has no separate {@link #VERIFY} step.
     */
    public enum Phase {
      /** Reading the pull request: diff, files, earlier rounds, CI and linked issues. */
      CONTEXT("context"),
      /** The review calls. */
      REVIEW("review"),
      /** Checking the review call's findings. */
      VERIFY("verify"),
      /** The summary call and the checks on its text. */
      SUMMARIZE("summarize"),
      /** Posting the review, the summary and the check run. */
      PUBLISH("publish");

      private final String wireName;

      Phase(String wireName) {
        this.wireName = wireName;
      }

      /** The name the dashboard reads. */
      public String wireName() {
        return wireName;
      }
    }

    public SessionEvent {
      data = Map.copyOf(data);
    }

    private static SessionEvent of(String type, ReviewSession session, Map<String, Object> data) {
      return new SessionEvent(
          type,
          session.id,
          session.getInstallationId(),
          session.getRepositoryId(),
          session.getRepository(),
          session.getPrNumber(),
          session.getPrTitle(),
          session.getCommitSha(),
          session.getTimestamp().toString(),
          data);
    }

    public static SessionEvent started(ReviewSession session) {
      return of("review.started", session, Map.of(KEY_STATUS, STATUS_IN_PROGRESS));
    }

    /** The review has moved on to {@code phase}. */
    public static SessionEvent phase(ReviewSession session, Phase phase) {
      return of(
          TYPE_PHASE, session, Map.of("phase", phase.wireName(), KEY_STATUS, STATUS_IN_PROGRESS));
    }

    public static SessionEvent stream(
        ReviewSession session,
        String chunk,
        String tail,
        int totalChars,
        int chunkIndex,
        int attempt) {
      return of(
          TYPE_STREAM,
          session,
          Map.of(
              "chunk",
              chunk,
              "tail",
              tail,
              "totalChars",
              totalChars,
              "chunkIndex",
              chunkIndex,
              KEY_ATTEMPT,
              attempt,
              KEY_STATUS,
              "streaming"));
    }

    /**
     * The review call's reasoning, apart from its output (#66): the same chunk and tail shape as
     * {@link #stream}.
     */
    public static SessionEvent reasoning(
        ReviewSession session,
        String chunk,
        String tail,
        int totalChars,
        int chunkIndex,
        int attempt) {
      return of(
          TYPE_REASONING,
          session,
          Map.of(
              "chunk",
              chunk,
              "tail",
              tail,
              "totalChars",
              totalChars,
              "chunkIndex",
              chunkIndex,
              KEY_ATTEMPT,
              attempt,
              KEY_STATUS,
              "reasoning"));
    }

    public static SessionEvent retry(
        ReviewSession session, int attempt, int maxAttempts, String reason) {
      return of(
          TYPE_RETRY,
          session,
          Map.of(
              KEY_ATTEMPT,
              attempt,
              "maxAttempts",
              maxAttempts,
              KEY_REASON,
              reason,
              KEY_STATUS,
              "retrying"));
    }

    public static SessionEvent streamFailed(
        ReviewSession session, int attempt, int maxAttempts, String reason) {
      return of(
          TYPE_STREAM_FAILED,
          session,
          Map.of(
              KEY_ATTEMPT,
              attempt,
              "maxAttempts",
              maxAttempts,
              KEY_REASON,
              reason,
              KEY_STATUS,
              "stream_failed"));
    }

    /**
     * What the review has spent so far, read off its session row after a model call's usage was
     * added to it (#66): every call the review made until now, the verifier's included.
     */
    public static SessionEvent progress(ReviewSession session) {
      return of(
          TYPE_PROGRESS,
          session,
          Map.of(
              "inputTokens",
              session.getInputTokens(),
              "outputTokens",
              session.getOutputTokens(),
              "totalTokens",
              session.getInputTokens() + session.getOutputTokens(),
              "cost",
              session.getCost(),
              "pricingMissing",
              session.isPricingMissing(),
              KEY_STATUS,
              STATUS_IN_PROGRESS));
    }

    /** Progress on a large multi-call review: reviewing batch {@code index} of {@code count}. */
    public static SessionEvent batch(ReviewSession session, int index, int count) {
      return of(
          "review.batch",
          session,
          Map.of("batchIndex", index, "batchCount", count, KEY_STATUS, STATUS_IN_PROGRESS));
    }

    public static SessionEvent completed(ReviewSession session) {
      var resolvedStatus =
          ReviewSession.STATUS_COMPLETED_DEGRADED.equals(session.getStatus())
              ? ReviewSession.STATUS_COMPLETED_DEGRADED
              : ReviewSession.STATUS_COMPLETED;
      var data = new LinkedHashMap<String, Object>();
      data.put("critical", session.getCriticalFindings());
      data.put("high", session.getHighFindings());
      data.put("medium", session.getMediumFindings());
      data.put("low", session.getLowFindings());
      data.put("totalTokens", session.getInputTokens() + session.getOutputTokens());
      data.put("inputTokens", session.getInputTokens());
      data.put("outputTokens", session.getOutputTokens());
      data.put("cost", session.getCost());
      data.put(KEY_DURATION_MS, session.getDurationMs());
      data.put(KEY_STATUS, resolvedStatus);
      data.put("degradedReasons", session.getDegradedReasons());
      return of(TYPE_COMPLETED, session, data);
    }

    public static SessionEvent failed(ReviewSession session) {
      var data = new LinkedHashMap<String, Object>();
      data.put(
          "errorType", session.getErrorMessage() != null ? session.getErrorMessage() : "Unknown");
      data.put(KEY_DURATION_MS, session.getDurationMs());
      data.put(KEY_STATUS, ReviewSession.STATUS_FAILED);
      if (session.getFailureCategory() != null) {
        data.put("failureCategory", session.getFailureCategory());
      }
      return of(TYPE_FAILED, session, data);
    }

    /** Terminal event for a review superseded by a newer PR head (#1372). */
    public static SessionEvent superseded(ReviewSession session) {
      var data = new LinkedHashMap<String, Object>();
      data.put("category", FailureCategory.SUPERSEDED.wireName());
      data.put(
          KEY_REASON,
          session.getErrorMessage() != null
              ? session.getErrorMessage()
              : "Superseded by a newer commit");
      data.put(KEY_DURATION_MS, session.getDurationMs());
      data.put(KEY_STATUS, ReviewSession.STATUS_SUPERSEDED);
      return of(TYPE_SUPERSEDED, session, data);
    }

    /** Terminal event for a review skipped before posting (e.g. pre-publish label gate). */
    public static SessionEvent skipped(ReviewSession session) {
      var data = new LinkedHashMap<String, Object>();
      if (session.getFailureCategory() != null) {
        data.put("category", session.getFailureCategory());
      }
      data.put(
          KEY_REASON,
          session.getErrorMessage() != null ? session.getErrorMessage() : "Review skipped");
      data.put(KEY_DURATION_MS, session.getDurationMs());
      data.put(KEY_STATUS, ReviewSession.STATUS_SKIPPED);
      return of(TYPE_SKIPPED, session, data);
    }
  }
}
