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
package dev.thiagogonzaga.thrillhousebot.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.OpenFindings;
import dev.thiagogonzaga.thrillhousebot.review.ReviewOrchestrator.ReviewRequest;
import dev.thiagogonzaga.thrillhousebot.review.ReviewResult;
import dev.thiagogonzaga.thrillhousebot.review.ReviewState;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiReviewTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ReviewNotifierTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-09-29T12:00:00Z"), ZoneOffset.UTC);
  private static final ReviewRequest REQUEST =
      ReviewRequest.builder("octo", "repo", 42)
          .commitSha("0123456789")
          .prTitle("Title")
          .prDescription("")
          .baseSha("base")
          .defaultBranch("main")
          .installationId(1L)
          .repositoryId(TestScopes.REPOSITORY_ID)
          .build();
  private static final ReviewResult CLEAN =
      ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
          .firstReview(true)
          .build();
  private static final String SESSION = "https://bot.example/session/x";
  private static final BotIdentity BOT = BotIdentity.of("thrillhousebot[bot]");

  private final WebhookDelivery delivery = mock(WebhookDelivery.class);
  private final List<Runnable> queued = new ArrayList<>();
  private final Executor executor = queued::add;

  private static NotificationSettings settings(Set<ReviewOutcome.Event> events) {
    return settings(events, false);
  }

  private static NotificationSettings settings(
      Set<ReviewOutcome.Event> events, boolean includeOpenFindings) {
    return new NotificationSettings(
        URI.create("https://hooks.example/secret"),
        NotificationFormat.JSON,
        Optional.empty(),
        events,
        false,
        includeOpenFindings,
        Duration.ofSeconds(5),
        3);
  }

  private ReviewNotifier notifier(Optional<NotificationSettings> settings) {
    return new ReviewNotifier(settings, delivery, executor, CLOCK, "0.7.0", BOT);
  }

  private WebhookDelivery.Request runQueuedAndCapture() {
    assertThat(queued).hasSize(1);
    queued.getFirst().run();
    var captor = ArgumentCaptor.forClass(WebhookDelivery.Request.class);
    verify(delivery).deliver(any(), captor.capture());
    return captor.getValue();
  }

  private String sentBodyFor(boolean includeOpenFindings) {
    var notifier =
        notifier(Optional.of(settings(Set.of(ReviewOutcome.Event.COMPLETED), includeOpenFindings)));

    notifier.reviewCompleted(
        REQUEST, SESSION, CLEAN, () -> new OpenFindings("[{\"file\":\"src/A.java\"}]", 0));

    return new String(runQueuedAndCapture().body(), StandardCharsets.UTF_8);
  }

  /** A custom App names itself in the chat message it sends. */
  @Test
  void aCustomLoginNamesItselfInTheChatMessage() {
    var slack =
        new NotificationSettings(
            URI.create("https://hooks.example/secret"),
            NotificationFormat.SLACK,
            Optional.empty(),
            Set.of(ReviewOutcome.Event.COMPLETED),
            false,
            false,
            Duration.ofSeconds(5),
            3);
    var notifier =
        new ReviewNotifier(
            Optional.of(slack),
            delivery,
            executor,
            CLOCK,
            "0.7.0",
            BotIdentity.of("acme-reviewer[bot]"));

    notifier.reviewCompleted(REQUEST, SESSION, CLEAN, null);

    assertThat(new String(runQueuedAndCapture().body(), StandardCharsets.UTF_8))
        .startsWith("{\"text\":\"Acme-reviewer review of <");
  }

  @Test
  void openFindingsAreSentOnceOptedIn() {
    assertThat(sentBodyFor(true))
        .contains("\"open_findings\":{\"v\":1,\"entries\":[{\"file\":\"src/A.java\"}]}");
  }

  @Test
  void openFindingsStayHomeUntilOptedInBecauseTheyNameFiles() {
    assertThat(sentBodyFor(false)).doesNotContain("open_findings").doesNotContain("src/A.java");
  }

  @Test
  void openFindingsAreNotComputedWhenNothingWouldSendThem() {
    Supplier<OpenFindings> computed =
        () -> {
          throw new AssertionError("open findings were computed");
        };

    notifier(Optional.empty()).reviewCompleted(REQUEST, SESSION, CLEAN, computed);
    notifier(Optional.of(settings(Set.of(ReviewOutcome.Event.COMPLETED), false)))
        .reviewCompleted(REQUEST, SESSION, CLEAN, computed);
    notifier(Optional.of(settings(Set.of(ReviewOutcome.Event.FAILED), true)))
        .reviewCompleted(REQUEST, SESSION, CLEAN, computed);

    for (var format : List.of(NotificationFormat.SLACK, NotificationFormat.DISCORD)) {
      var json = settings(Set.of(ReviewOutcome.Event.COMPLETED), true);
      var chat =
          new NotificationSettings(
              json.url(),
              format,
              json.secret(),
              json.events(),
              json.includeContent(),
              true,
              json.timeout(),
              json.maxAttempts());
      notifier(Optional.of(chat)).reviewCompleted(REQUEST, SESSION, CLEAN, computed);
    }

    assertThat(queued).hasSize(3);
  }

  @Test
  void offByDefaultIsANoOp() {
    var notifier = notifier(Optional.empty());

    notifier.reviewCompleted(REQUEST, SESSION, CLEAN, null);
    notifier.reviewFailed(REQUEST, SESSION, new RuntimeException("x"));

    assertThat(queued).isEmpty();
    verifyNoInteractions(delivery);
  }

  @Test
  void completedReviewIsRenderedAndDeliveredOffThread() throws Exception {
    var active = settings(Set.of(ReviewOutcome.Event.COMPLETED, ReviewOutcome.Event.FAILED));
    var notifier = notifier(Optional.of(active));

    notifier.reviewCompleted(REQUEST, SESSION, CLEAN, null);

    // Nothing is sent on the caller's thread: the delivery waits on the executor.
    verifyNoInteractions(delivery);
    var request = runQueuedAndCapture();
    verify(delivery).deliver(eq(active), any());
    assertThat(request.event()).isEqualTo("review.completed");
    assertThat(request.userAgent()).isEqualTo("ThrillhouseBot/0.7.0");
    assertThat(request.deliveryId()).isNotBlank();
    var json = TestMappers.strict().readTree(request.body());
    assertThat(json.get("timestamp").asString()).isEqualTo("2026-09-29T12:00:00Z");
    assertThat(json.at("/pull_request/head_sha").asString()).isEqualTo("0123456789");
    assertThat(json.get("session_url").asString()).isEqualTo(SESSION);
    assertThat(json.at("/review/verdict").asString()).isEqualTo("APPROVE");
  }

  @Test
  void failedReviewCarriesItsCategory() throws Exception {
    var notifier = notifier(Optional.of(settings(Set.of(ReviewOutcome.Event.FAILED))));

    notifier.reviewFailed(
        REQUEST,
        SESSION,
        new RuntimeException(
            new AiReviewTimeoutException("slow", 2, Duration.ofSeconds(300), null)));

    var request = runQueuedAndCapture();
    assertThat(request.event()).isEqualTo("review.failed");
    var json = TestMappers.strict().readTree(request.body());
    assertThat(json.at("/failure/category").asString()).isEqualTo("ai_timeout");
  }

  @Test
  void eventsTheOperatorLeftOutAreNotSent() {
    var notifier = notifier(Optional.of(settings(Set.of(ReviewOutcome.Event.FAILED))));

    notifier.reviewCompleted(REQUEST, SESSION, CLEAN, null);

    assertThat(queued).isEmpty();
    verifyNoInteractions(delivery);
  }

  @Test
  void aRefusingExecutorNeverReachesTheReview() {
    Executor refusing =
        task -> {
          throw new RejectedExecutionException("shutting down");
        };
    var notifier =
        new ReviewNotifier(
            Optional.of(settings(Set.of(ReviewOutcome.Event.COMPLETED))),
            delivery,
            refusing,
            CLOCK,
            "v",
            BOT);

    assertThatCode(() -> notifier.reviewCompleted(REQUEST, SESSION, CLEAN, null))
        .doesNotThrowAnyException();
    verify(delivery, never()).deliver(any(), any());
  }

  @Test
  void productionConstructorResolvesTheConfiguration() {
    var config = mock(ThrillhouseConfig.class);
    var notifications = mock(ThrillhouseConfig.NotificationsConfig.class);
    var webhook = mock(ThrillhouseConfig.NotificationsConfig.OutgoingWebhookConfig.class);
    when(config.notifications()).thenReturn(notifications);
    when(notifications.webhook()).thenReturn(webhook);
    when(webhook.url()).thenReturn(Optional.empty());
    var executorService = mock(ExecutorService.class);

    var notifier =
        new ReviewNotifier(config, HttpClient.newHttpClient(), executorService, "unknown", BOT);
    notifier.reviewCompleted(REQUEST, SESSION, CLEAN, null);

    verifyNoInteractions(executorService);
  }
}
