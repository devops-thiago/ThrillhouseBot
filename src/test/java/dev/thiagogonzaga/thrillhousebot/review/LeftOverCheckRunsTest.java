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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions;
import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions.Interrupted;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCheckRunClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCheckRunClient.CheckRunsResponse.CheckRun;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCheckRunClient.CheckRunsResponse.CheckRun.App;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCheckRunClient.UpdateCheckRunRequest;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import jakarta.ws.rs.WebApplicationException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/** Which check run a killed review left behind, and how it ends (#1879). */
class LeftOverCheckRunsTest {

  private static final String AUTH = "Bearer t";
  private static final String HEAD = "abc123";
  private static final String NAME = CheckRunManager.CHECK_NAME;
  private static final String OWN_PAGE = "https://bot.example/session/id-5";
  private static final String RUNNING = "in_progress";
  private static final String BEFORE = "2026-12-22T09:59:59Z";
  private static final Instant PROCESS_START = Instant.parse("2026-12-22T10:00:00Z");
  private static final LeftOverCheckRuns.Restart RESTART =
      new LeftOverCheckRuns.Restart(PROCESS_START, Set.of());
  private static final App OWN = new App(12345L, "thrillhousebot", "ThrillhouseBot");
  private static final InterruptedRounds.Posted NOTHING = new InterruptedRounds.Posted(null);

  private final InterruptedSessions sessions = mock(InterruptedSessions.class);
  private final GitHubCheckRunClient client = mock(GitHubCheckRunClient.class);
  private final ThrillhouseConfig config = mock(ThrillhouseConfig.class, RETURNS_DEEP_STUBS);
  private final LeftOverCheckRuns leftOver =
      new LeftOverCheckRuns(sessions, client, new CheckRunManager(client), config);

  @BeforeEach
  void ownApp() {
    when(config.github().appId()).thenReturn(" 12345 ");
  }

  private static Interrupted session(String head) {
    return new Interrupted(
        5, "id-5", TestScopes.scope("o/r"), "o/r", 7, head, Instant.EPOCH, "event", null);
  }

  private void onHead(CheckRun... runs) {
    when(client.getNamedCheckRuns(any(), any(), any(), any(), any(), any()))
        .thenReturn(List.of(runs));
  }

  private static CheckRun run(long id, String name, String status, App app, String startedAt) {
    return CheckRun.builder(id).name(name).status(status).app(app).startedAt(startedAt).build();
  }

  private static CheckRun linkedTo(String page) {
    return CheckRun.builder(11)
        .name(NAME)
        .status(RUNNING)
        .app(OWN)
        .startedAt(BEFORE)
        .detailsUrl(page)
        .build();
  }

  private String concludedAs() {
    var update = ArgumentCaptor.forClass(UpdateCheckRunRequest.class);
    verify(client).updateCheckRun(any(), any(), any(), any(), eq(11L), update.capture());
    return update.getValue().conclusion();
  }

  /** Two pull requests can have one head, and GitHub lists the check runs of both on it. */
  @ParameterizedTest
  @ValueSource(strings = {"https://bot.example/session/id-6", "https://github.com/apps/bot"})
  @NullSource
  void aRunThatIsNotKnownToBeTheReviewsOwnLetsNoMergeThrough(String page) {
    onHead(linkedTo(page));

    leftOver.conclude(AUTH, session(HEAD), new InterruptedRounds.Posted("APPROVED"), RESTART);

    assertEquals("cancelled", concludedAs());
  }

  private static CheckRun ownRun(long id) {
    return CheckRun.builder(id)
        .name(NAME)
        .status(RUNNING)
        .app(OWN)
        .startedAt(BEFORE)
        .detailsUrl(OWN_PAGE)
        .build();
  }

  private void failToConclude(long id, int status) {
    doThrow(new WebApplicationException(status))
        .when(client)
        .updateCheckRun(any(), any(), any(), any(), eq(id), any());
  }

  @ParameterizedTest
  @CsvSource({"422,true", "404,true", "500,false", "429,false"})
  void oneThatFailsDoesNotKeepTheNextFromBeingConcluded(int status, boolean done) {
    onHead(ownRun(1), ownRun(2));
    failToConclude(1, status);

    assertEquals(done, leftOver.conclude(AUTH, session(HEAD), NOTHING, RESTART));

    verify(client).updateCheckRun(any(), any(), any(), any(), eq(2L), any());
  }

  @Test
  void theLastOneFailingIsToldToo() {
    onHead(ownRun(1), ownRun(2));
    failToConclude(2, 503);

    assertFalse(leftOver.conclude(AUTH, session(HEAD), NOTHING, RESTART));
  }

  @ParameterizedTest
  @CsvSource({"422,true", "502,false"})
  void aListingThatFailsIsAskedForAgainUnlessGitHubRefusedIt(int status, boolean done) {
    when(client.getNamedCheckRuns(any(), any(), any(), any(), any(), any()))
        .thenThrow(new WebApplicationException(status));

    assertEquals(done, leftOver.conclude(AUTH, session(HEAD), NOTHING, RESTART));
  }

  /** The order in which two interrupted reviews of one head are looked at changes nothing. */
  @Test
  void aRunOfASessionStillToBeLookedAtIsLeftToIt() {
    onHead(linkedTo("https://bot.example/session/id-6"));

    assertTrue(
        leftOver.conclude(
            AUTH,
            session(HEAD),
            NOTHING,
            new LeftOverCheckRuns.Restart(PROCESS_START, Set.of("id-6"))));
    assertNothingConcluded();

    leftOver.conclude(AUTH, session(HEAD), NOTHING, RESTART);
    assertEquals("cancelled", concludedAs());
  }

  /** A review of this process on the same head: its session was stored after the start. */
  private void reviewing(String publicId) {
    when(sessions.createdSince(TestScopes.scope("o/r"), HEAD, PROCESS_START))
        .thenReturn(List.of(publicId));
  }

  private static CheckRun started(String at, String page) {
    return CheckRun.builder(11)
        .name(NAME)
        .status(RUNNING)
        .app(OWN)
        .startedAt(at)
        .detailsUrl(page)
        .build();
  }

  /** This host's clock ahead of GitHub's makes such a check run look older than the process. */
  @ParameterizedTest
  @CsvSource(
      nullValues = "none",
      value = {
        "2026-12-22T09:59:55Z, https://bot.example/session/id-9",
        "2026-12-22T09:00:00Z, https://bot.example/session/id-9",
        "2026-12-22T09:59:55Z, none",
        "2026-12-22T09:59:00Z, none",
        "2026-12-22T10:00:05Z, https://github.com/apps/bot",
        "none, none",
        "not a time, none"
      })
  void theCheckRunOfAReviewOfThisProcessIsNeverConcluded(String at, String page) {
    reviewing("id-9");
    onHead(started(at, page));

    assertTrue(leftOver.conclude(AUTH, session(HEAD), NOTHING, RESTART));

    assertNothingConcluded();
  }

  /** What the last process left on that head is still concluded beside it. */
  @ParameterizedTest
  @CsvSource(
      nullValues = "none",
      value = {
        "2026-12-22T10:00:40Z, https://bot.example/session/id-6",
        "2026-12-22T09:58:59Z, none"
      })
  void anotherCheckRunOfThatHeadIsConcludedAllTheSame(String at, String page) {
    reviewing("id-9");
    onHead(started(at, page));

    leftOver.conclude(AUTH, session(HEAD), NOTHING, RESTART);

    assertEquals("cancelled", concludedAs());
  }

  @Test
  void aReviewStartsWithItsOwnCheckRunInGitHubsTime() {
    onHead(
        started("2026-12-22T09:00:00Z", "https://bot.example/session/id-4"),
        started("2026-12-22T09:30:05Z", OWN_PAGE),
        started("2026-12-22T09:30:00Z", OWN_PAGE),
        started(null, OWN_PAGE),
        started("2026-12-22T09:00:00Z", null));

    assertEquals(
        Optional.of(Instant.parse("2026-12-22T09:30:00Z")), leftOver.startOf(AUTH, session(HEAD)));
  }

  @Test
  void aStartThatIsNotKnownIsEmpty() {
    onHead(started("2026-12-22T09:00:00Z", null));
    assertEquals(Optional.empty(), leftOver.startOf(AUTH, session(HEAD)));
    assertEquals(Optional.empty(), leftOver.startOf(AUTH, session("")));

    when(client.getNamedCheckRuns(any(), any(), any(), any(), any(), any()))
        .thenThrow(new WebApplicationException(502));
    assertEquals(Optional.empty(), leftOver.startOf(AUTH, session(HEAD)));
  }

  /** The start of a check run is GitHub's time, and this host's clock can be behind it. */
  @Test
  void theReviewsOwnRunIsLeftOverWhateverTheClocksSay() {
    onHead(
        CheckRun.builder(11)
            .name(NAME)
            .status(RUNNING)
            .app(OWN)
            .startedAt("2026-12-22T10:00:40Z")
            .detailsUrl(OWN_PAGE)
            .build());

    leftOver.conclude(AUTH, session(HEAD), NOTHING, RESTART);

    assertEquals("cancelled", concludedAs());
  }

  private void assertNothingConcluded() {
    verify(client, never()).updateCheckRun(any(), any(), any(), any(), anyLong(), any());
  }

  @ParameterizedTest
  @CsvSource(
      nullValues = "none",
      value = {
        "none, cancelled",
        "COMMENTED, cancelled",
        "DISMISSED, cancelled",
        "APPROVED, success",
        "CHANGES_REQUESTED, failure"
      })
  void theCheckRunEndsAsTheReviewDid(String verdict, String conclusion) {
    onHead(ownRun(11));

    leftOver.conclude(AUTH, session(HEAD), new InterruptedRounds.Posted(verdict), RESTART);

    var update = ArgumentCaptor.forClass(UpdateCheckRunRequest.class);
    verify(client).updateCheckRun(eq(AUTH), any(), eq("o"), eq("r"), eq(11L), update.capture());
    assertEquals(conclusion, update.getValue().conclusion());
    assertEquals(LeftOverCheckRuns.TITLE, update.getValue().output().title());
    assertEquals(
        verdict != null, update.getValue().output().summary().contains("had posted this review"));
  }

  @Test
  void whatIsNotLeftOverIsNotTouched() {
    onHead(
        run(1, "build", RUNNING, OWN, BEFORE),
        run(2, NAME, "completed", OWN, BEFORE),
        run(3, NAME, RUNNING, new App(9L, "other", "Other"), BEFORE),
        run(4, NAME, RUNNING, new App(null, "other", "Other"), BEFORE),
        run(5, NAME, RUNNING, null, BEFORE));

    leftOver.conclude(AUTH, session(HEAD), NOTHING, RESTART);

    assertNothingConcluded();
    verify(client).getNamedCheckRuns(eq(AUTH), any(), eq("o"), eq("r"), eq(HEAD), eq(NAME));
  }

  @Test
  void aReviewThatNeverReadAHeadHasNoCheckRun() {
    leftOver.conclude(AUTH, session(""), NOTHING, RESTART);

    verifyNoInteractions(client);
    assertTrue(session("").commitSha().isBlank());
  }
}
