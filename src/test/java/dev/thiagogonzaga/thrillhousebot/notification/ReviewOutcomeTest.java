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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.exception.AuthenticationException;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.exception.ModelNotFoundException;
import dev.langchain4j.exception.RateLimitException;
import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthException;
import dev.thiagogonzaga.thrillhousebot.review.DegradationReason;
import dev.thiagogonzaga.thrillhousebot.review.ReviewContextLoader;
import dev.thiagogonzaga.thrillhousebot.review.ReviewPostException;
import dev.thiagogonzaga.thrillhousebot.review.ReviewResult;
import dev.thiagogonzaga.thrillhousebot.review.ReviewState;
import dev.thiagogonzaga.thrillhousebot.review.ReviewTerminalOutcome;
import dev.thiagogonzaga.thrillhousebot.review.SummaryDegradation;
import dev.thiagogonzaga.thrillhousebot.review.VerificationCoverage;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiApiKeyRejectedException;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiContextWindowExceededException;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiResponseTruncatedException;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiReviewException;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiReviewTimeoutException;
import dev.thiagogonzaga.thrillhousebot.review.ai.MalformedAnswers;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenSpendCeilingExceededException;
import jakarta.ws.rs.WebApplicationException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;

/** The value types behind the outgoing notification: outcome, event, format, failure category. */
class ReviewOutcomeTest {

  private static final ReviewResult CLEAN =
      ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
          .firstReview(true)
          .build();

  @Test
  void completedOutcomeCarriesTheResult() {
    var outcome = ReviewOutcome.completed("o", "r", 7, "sha", "t", "https://s", CLEAN);

    assertThat(outcome.event()).isEqualTo(ReviewOutcome.Event.COMPLETED);
    assertThat(outcome.terminalOutcome()).isEqualTo(ReviewTerminalOutcome.COMPLETED);
    assertThat(outcome.result()).isSameAs(CLEAN);
    assertThat(outcome.failure()).isNull();
    assertThat(outcome.repository()).isEqualTo("o/r");
    assertThat(outcome.pullRequestUrl()).isEqualTo("https://github.com/o/r/pull/7");
  }

  @Test
  void failedOutcomeCarriesTheCategory() {
    var outcome =
        ReviewOutcome.failed("o", "r", 7, "sha", "t", "https://s", FailureCategory.AI_TIMEOUT);

    assertThat(outcome.event()).isEqualTo(ReviewOutcome.Event.FAILED);
    assertThat(outcome.terminalOutcome()).isEqualTo(ReviewTerminalOutcome.FAILED);
    assertThat(outcome.result()).isNull();
    assertThat(outcome.failure()).isEqualTo(FailureCategory.AI_TIMEOUT);
  }

  @Test
  void anOutcomeMustMatchItsEvent() {
    assertThatThrownBy(
            () ->
                new ReviewOutcome(
                    ReviewOutcome.Event.COMPLETED, "o", "r", 1, "s", "t", "u", null, null, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new ReviewOutcome(
                    ReviewOutcome.Event.FAILED, "o", "r", 1, "s", "t", "u", CLEAN, null, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new ReviewOutcome(
                    ReviewOutcome.Event.COMPLETED,
                    "o",
                    "r",
                    1,
                    "s",
                    "t",
                    "u",
                    CLEAN,
                    FailureCategory.INTERNAL,
                    null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new ReviewOutcome(
                    ReviewOutcome.Event.FAILED, "o", "r", 1, "s", "t", "u", null, null, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new ReviewOutcome(null, "o", "r", 1, "s", "t", "u", null, null, null))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  void eventsParseCaseInsensitivelyAndNameTheirWire() {
    assertThat(ReviewOutcome.Event.from(" COMPLETED ")).contains(ReviewOutcome.Event.COMPLETED);
    assertThat(ReviewOutcome.Event.from("failed")).contains(ReviewOutcome.Event.FAILED);
    assertThat(ReviewOutcome.Event.from("started")).isEmpty();
    assertThat(ReviewOutcome.Event.from(null)).isEmpty();
    assertThat(ReviewOutcome.Event.COMPLETED.wireName()).isEqualTo("review.completed");
    assertThat(ReviewOutcome.Event.FAILED.configName()).isEqualTo("failed");
  }

  @Test
  void formatsParseCaseInsensitively() {
    assertThat(NotificationFormat.from("JSON")).contains(NotificationFormat.JSON);
    assertThat(NotificationFormat.from(" slack ")).contains(NotificationFormat.SLACK);
    assertThat(NotificationFormat.from("Discord")).contains(NotificationFormat.DISCORD);
    assertThat(NotificationFormat.from("teams")).isEmpty();
    assertThat(NotificationFormat.from(null)).isEmpty();
  }

  @Test
  void failureCategoryComesFromTheMostSpecificCauseAnywhereInTheChain() {
    assertThat(
            FailureCategory.of(
                new ReviewPostException("post", new AiResponseTruncatedException("cut"))))
        .isEqualTo(FailureCategory.AI_RESPONSE_TRUNCATED);
    assertThat(
            FailureCategory.of(
                new RuntimeException(new AiContextWindowExceededException("too big", null))))
        .isEqualTo(FailureCategory.AI_CONTEXT_WINDOW_EXCEEDED);
    assertThat(
            FailureCategory.of(
                new AiReviewTimeoutException("slow", 2, Duration.ofSeconds(300), null)))
        .isEqualTo(FailureCategory.AI_TIMEOUT);
    assertThat(FailureCategory.of(new TokenSpendCeilingExceededException(10, 5)))
        .isEqualTo(FailureCategory.TOKEN_SPEND_CEILING);
    assertThat(FailureCategory.of(new AiReviewException("boom", 5, null)))
        .isEqualTo(FailureCategory.AI_ERROR);
    assertThat(FailureCategory.of(new GitHubAuthException("jwt", null)))
        .isEqualTo(FailureCategory.GITHUB_AUTH);
    assertThat(FailureCategory.of(new ReviewPostException("post", null)))
        .isEqualTo(FailureCategory.PUBLISH_FAILED);
    assertThat(FailureCategory.of(new WebApplicationException(502)))
        .isEqualTo(FailureCategory.GITHUB_API);
    assertThat(FailureCategory.of(new IllegalStateException("?")))
        .isEqualTo(FailureCategory.INTERNAL);
    assertThat(FailureCategory.of(null)).isEqualTo(FailureCategory.INTERNAL);
    assertThat(FailureCategory.GITHUB_API.wireName()).isEqualTo("github_api");
    assertThat(FailureCategory.PROVIDER_KEY_REJECTED.wireName()).isEqualTo("provider_key_rejected");
    assertThat(FailureCategory.PROVIDER_UNAVAILABLE.wireName()).isEqualTo("provider_unavailable");
    assertThat(FailureCategory.INTERRUPTED_SHUTDOWN.wireName()).isEqualTo("interrupted_shutdown");
    assertThat(FailureCategory.SUPERSEDED.wireName()).isEqualTo("superseded");
    assertThat(FailureCategory.BUDGET_SKIPPED.wireName()).isEqualTo("budget_skipped");
  }

  @Test
  void classifiesProviderKeyRejectionUnavailableShutdownAndSupersededSpecifically() {
    assertThat(FailureCategory.of(new AiApiKeyRejectedException("bad key", null)))
        .isEqualTo(FailureCategory.PROVIDER_KEY_REJECTED);
    assertThat(
            FailureCategory.of(
                new AiReviewException("boom", 1, new AuthenticationException("401"))))
        .isEqualTo(FailureCategory.PROVIDER_KEY_REJECTED);
    assertThat(FailureCategory.of(new AiReviewException("boom", 1, new HttpException(403, "no"))))
        .isEqualTo(FailureCategory.PROVIDER_KEY_REJECTED);

    assertThat(
            FailureCategory.of(
                new AiReviewException("down", 3, new InternalServerException("500"))))
        .isEqualTo(FailureCategory.PROVIDER_UNAVAILABLE);
    assertThat(FailureCategory.of(new AiReviewException("down", 3, new HttpException(503, "busy"))))
        .isEqualTo(FailureCategory.PROVIDER_UNAVAILABLE);
    assertThat(FailureCategory.of(new AiReviewException("429", 3, new RateLimitException("429"))))
        .isEqualTo(FailureCategory.PROVIDER_UNAVAILABLE);
    assertThat(FailureCategory.of(new AiReviewException("429", 3, new HttpException(429, "limit"))))
        .isEqualTo(FailureCategory.PROVIDER_UNAVAILABLE);
    assertThat(
            FailureCategory.of(
                new AiReviewException("io", 3, new ConnectException("Connection refused"))))
        .isEqualTo(FailureCategory.PROVIDER_UNAVAILABLE);
    assertThat(
            FailureCategory.of(
                new AiReviewException("timeout", 3, new SocketTimeoutException("read timed out"))))
        .isEqualTo(FailureCategory.PROVIDER_UNAVAILABLE);
    assertThat(
            FailureCategory.of(
                new AiReviewException("dns", 3, new UnknownHostException("api.example"))))
        .isEqualTo(FailureCategory.PROVIDER_UNAVAILABLE);
    assertThat(
            FailureCategory.of(
                new AiReviewException("http timeout", 3, new HttpTimeoutException("timed out"))))
        .isEqualTo(FailureCategory.PROVIDER_UNAVAILABLE);
    assertThat(FailureCategory.of(new ConnectException("not wrapped in AiReviewException")))
        .isEqualTo(FailureCategory.INTERNAL);
    assertThat(
            FailureCategory.of(new AiReviewException("generic io", 3, new IOException("not net"))))
        .isEqualTo(FailureCategory.AI_ERROR);
    assertThat(
            FailureCategory.of(
                new AiReviewException(
                    "jackson2 parse failure",
                    1,
                    new com.fasterxml.jackson.core.JsonParseException(
                        (com.fasterxml.jackson.core.JsonParser) null, "Unexpected character"))))
        .isEqualTo(FailureCategory.AI_ERROR);
    assertThat(
            FailureCategory.of(
                new AiReviewException("missing model", 1, new ModelNotFoundException("nope"))))
        .isEqualTo(FailureCategory.AI_ERROR);
    assertThat(
            FailureCategory.of(
                new AiReviewException("bad request", 1, new HttpException(400, "bad"))))
        .isEqualTo(FailureCategory.AI_ERROR);
    assertThat(
            FailureCategory.of(new AiReviewException("malformed", 1, MalformedAnswers.refused())))
        .isEqualTo(FailureCategory.AI_ERROR);
    assertThat(
            FailureCategory.of(
                new AiReviewException(
                    "bad json",
                    1,
                    new IllegalArgumentException(
                        "Model response is not valid review JSON",
                        new JacksonException("Unexpected character") {}))))
        .isEqualTo(FailureCategory.AI_ERROR);

    assertThat(
            FailureCategory.of(new AiReviewException("interrupted", 1, new InterruptedException())))
        .isEqualTo(FailureCategory.INTERRUPTED_SHUTDOWN);

    var stale = ReviewContextLoader.isHeadMoved(new RuntimeException("not stale"));
    assertThat(stale).isFalse();
  }

  @Test
  void completedOutcomeReportsCompletedDegradedWhenResultHasDegradations() {
    var degraded =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .truncation(
                ReviewResult.TruncationDetail.builder()
                    .verification(new VerificationCoverage(2, 0))
                    .summaryDegradation(SummaryDegradation.SUMMARY_FAILED)
                    .build())
            .build();

    var outcome = ReviewOutcome.completed("o", "r", 7, "sha", "t", "https://s", degraded);

    assertThat(outcome.terminalOutcome()).isEqualTo(ReviewTerminalOutcome.COMPLETED_DEGRADED);
    assertThat(outcome.result().degradedReasons())
        .containsExactly(
            DegradationReason.VERIFIER_FAILED_OPEN, DegradationReason.SUMMARY_DEGRADED);
  }
}
