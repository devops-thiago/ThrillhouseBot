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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions;
import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions.Interrupted;
import dev.thiagogonzaga.thrillhousebot.github.AllowedAccounts;
import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.PullRequestDetails;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.Ref;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.webhook.PrPauseService;
import dev.thiagogonzaga.thrillhousebot.webhook.ReviewTriggerFilter;
import dev.thiagogonzaga.thrillhousebot.webhook.WebhookPayload;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/** Which interrupted review is run again, from its pull request as it is now (#1879). */
class InterruptedReviewCheckTest {

  private static final String AUTH = "Bearer t";
  private static final String OWNER = "owner";
  private static final String REPO = "repo";
  private static final int PR = 7;
  private static final LeftOverCheckRuns.Restart RESTART =
      new LeftOverCheckRuns.Restart(Instant.parse("2026-12-22T10:00:00Z"), Set.of("id-6"));
  private static final String EVENT = "event";
  private static final String COMMAND = "command";

  private final InterruptedSessions sessions = mock(InterruptedSessions.class);
  private final InterruptedRounds rounds = mock(InterruptedRounds.class);
  private final LeftOverCheckRuns checkRuns = mock(LeftOverCheckRuns.class);
  private final PrPauseService pauses = mock(PrPauseService.class);
  private final ReviewTriggerFilter filter = mock(ReviewTriggerFilter.class);
  private final PullRequestLabelGate labels = mock(PullRequestLabelGate.class);
  private final GitHubAuthClient authClient = mock(GitHubAuthClient.class);
  private final GitHubPullRequestClient pulls = mock(GitHubPullRequestClient.class);
  private final ReviewSkipEmitter skips = mock(ReviewSkipEmitter.class);
  private InterruptedRounds.Posted posted = new InterruptedRounds.Posted(null);

  @BeforeEach
  void anOpenPullRequest() {
    when(authClient.getAuthHeader(TestScopes.INSTALLATION_ID, REPO)).thenReturn(AUTH);
    when(sessions.nextStart(any())).thenReturn(Optional.empty());
    when(rounds.settle(any(), any(Interrupted.class))).thenAnswer(_ -> posted);
    when(filter.skipReason(any(), any())).thenReturn(Optional.empty());
    when(checkRuns.conclude(any(), any(), any(), any())).thenReturn(true);
    pullRequest(open().build());
  }

  private static PullRequestDetails.Builder open() {
    return PullRequestDetails.builder()
        .title("Title")
        .body("Body")
        .head(new Ref("newer", "feature"))
        .base(new Ref("base", "main"))
        .state("open")
        .author("dev")
        .repositoryId(TestScopes.repositoryId("owner/repo"))
        .defaultBranch("trunk");
  }

  private void pullRequest(PullRequestDetails pr) {
    when(pulls.getPullRequest(any(), any(), any(), any(), anyInt())).thenReturn(pr);
  }

  private static Interrupted session(String startedBy) {
    return new Interrupted(
        5,
        "id-5",
        TestScopes.scope("owner/repo"),
        "owner/repo",
        PR,
        "head",
        Instant.EPOCH,
        startedBy,
        null);
  }

  private Optional<ReviewOrchestrator.ReviewRequest> rerunOf(Interrupted session) {
    return rerunOf(session, List.of());
  }

  private Optional<ReviewOrchestrator.ReviewRequest> rerunOf(
      Interrupted session, List<String> allowed) {
    return check(allowed).decide(session, RESTART).rerun();
  }

  private InterruptedReviewCheck check(List<String> allowed) {
    return new InterruptedReviewCheck(
        sessions,
        rounds,
        checkRuns,
        new AllowedAccounts(allowed),
        pauses,
        filter,
        labels,
        authClient,
        pulls,
        skips);
  }

  private void assertSkipped(ReviewSkipReason reason) {
    verify(skips)
        .recordSkip(
            eq(reason),
            eq(TestScopes.INSTALLATION_ID),
            eq(OWNER),
            eq(REPO),
            eq(PR),
            contains("not run again"));
  }

  private void assertTidied(Interrupted session) {
    verify(rounds).settle(AUTH, session);
    verify(checkRuns).conclude(AUTH, session, posted, RESTART);
  }

  @ParameterizedTest
  @ValueSource(strings = EVENT)
  @NullSource
  void anAutomaticReviewIsRunAgainAtTheCurrentHead(String startedBy) {
    var session = session(startedBy);

    var request = rerunOf(session).orElseThrow();

    assertEquals(
        ReviewOrchestrator.ReviewRequest.builder(OWNER, REPO, PR)
            .commitSha("newer")
            .prTitle("Title")
            .prDescription("Body")
            .baseSha("base")
            .baseRef("main")
            .defaultBranch("trunk")
            .installationId(TestScopes.INSTALLATION_ID)
            .repositoryId(TestScopes.repositoryId("owner/repo"))
            .rerunOf("id-5")
            .build(),
        request);
    assertTidied(session);
    verifyNoInteractions(skips);
  }

  @Test
  void aCommandStaysACommandAndPassesTheFilters() {
    var request = rerunOf(session(COMMAND)).orElseThrow();

    assertTrue(request.isManualTrigger());
    verifyNoInteractions(filter, labels);
  }

  @Test
  void whatGitHubLeavesOutIsEmptyInTheRequest() {
    pullRequest(open().body(null).defaultBranch(null).author(null).build());

    var request = rerunOf(session(EVENT)).orElseThrow();

    assertEquals("", request.prDescription());
    assertEquals("", request.defaultBranch());
  }

  @Test
  void anAccountNoLongerServedGetsNoCallAtAll() {
    assertTrue(rerunOf(session(EVENT), List.of("someone-else")).isEmpty());

    verifyNoInteractions(authClient, pulls, rounds, checkRuns, skips);
  }

  @Test
  void aNameThatIsAnotherRepositoryNowIsLeftAlone() {
    pullRequest(open().repositoryId(1L).build());

    assertTrue(rerunOf(session(EVENT)).isEmpty());

    verifyNoInteractions(rounds, checkRuns, skips);
  }

  @Test
  void aRerunIsNotRunAgainButItsRemainsAreTidied() {
    var session = session("restart");

    assertTrue(rerunOf(session).isEmpty());

    assertTidied(session);
  }

  @Test
  void aPullRequestReviewedSinceIsLeftAloneButForTheCheckRun() {
    when(sessions.nextStart(any())).thenReturn(Optional.of(Instant.EPOCH));
    var before = new InterruptedRounds.Posted("APPROVED");
    var session = session(EVENT);
    when(rounds.postedBy(AUTH, session)).thenReturn(before);

    assertTrue(rerunOf(session).isEmpty());

    verify(checkRuns).conclude(AUTH, session, before, RESTART);
    // The review that followed settled it when it started.
    verify(rounds, never()).settle(any(), any(Interrupted.class));
  }

  @Test
  void aVerdictOnAnEarlierHeadDoesNotStandForCommitsPushedSince() {
    posted = new InterruptedRounds.Posted("APPROVED");

    assertEquals("newer", rerunOf(session(EVENT)).orElseThrow().commitSha());
  }

  @Test
  void aReviewThatHadPostedItsVerdictIsLeftAlone() {
    posted = new InterruptedRounds.Posted("COMMENTED");
    pullRequest(open().head(new Ref("HEAD", "feature")).build());
    var session = session(EVENT);

    assertTrue(rerunOf(session).isEmpty());

    assertTidied(session);
  }

  @ParameterizedTest
  @ValueSource(strings = {EVENT, COMMAND})
  void aClosedPullRequestIsNotReviewed(String startedBy) {
    pullRequest(open().state("closed").build());
    var session = session(startedBy);

    assertTrue(rerunOf(session).isEmpty());

    assertTidied(session);
    assertSkipped(ReviewSkipReason.PULL_REQUEST_CLOSED);
  }

  /** Settling and concluding take calls of their own before the decision is made. */
  @Test
  void whatHappensToThePullRequestWhileItsRemainsAreTidiedCounts() {
    when(checkRuns.conclude(any(), any(), any(), any()))
        .thenAnswer(
            _ -> {
              pullRequest(open().state("closed").build());
              return true;
            });

    assertTrue(rerunOf(session(EVENT)).isEmpty());

    assertSkipped(ReviewSkipReason.PULL_REQUEST_CLOSED);
  }

  @Test
  void aHeadPushedWhileItsRemainsAreTidiedIsTheOneReviewed() {
    when(checkRuns.conclude(any(), any(), any(), any()))
        .thenAnswer(
            _ -> {
              pullRequest(open().head(new Ref("newest", "feature")).build());
              return true;
            });

    assertEquals("newest", rerunOf(session(EVENT)).orElseThrow().commitSha());
  }

  @Test
  void aCheckRunGitHubDidNotConcludeIsToldWithWhatTheReviewHadPosted() {
    posted = new InterruptedRounds.Posted("APPROVED");
    var session = session(EVENT);
    var check = check(List.of());

    assertTrue(check.decide(session, RESTART).toConclude().isEmpty());

    when(checkRuns.conclude(AUTH, session, posted, RESTART)).thenReturn(false, true);
    assertEquals(Optional.of(posted), check.decide(session, RESTART).toConclude());
    assertTrue(check.conclude(session, posted, RESTART));
  }

  @ParameterizedTest
  @ValueSource(strings = {EVENT, COMMAND})
  void aPausedPullRequestIsNotReviewed(String startedBy) {
    when(pauses.isPaused(TestScopes.scope("owner/repo"), OWNER, REPO, PR)).thenReturn(true);

    assertTrue(rerunOf(session(startedBy)).isEmpty());

    assertSkipped(ReviewSkipReason.PAUSED);
  }

  @Test
  void theTriggerFiltersReadThePullRequestAsItIsNow() {
    pullRequest(open().draft(true).build());
    when(filter.skipReason(any(), any()))
        .thenReturn(Optional.of(new ReviewTriggerFilter.Skip(ReviewSkipReason.DRAFT, "a draft")));

    assertTrue(rerunOf(session(EVENT)).isEmpty());

    assertSkipped(ReviewSkipReason.DRAFT);
    var asked = ArgumentCaptor.forClass(WebhookPayload.PullRequest.class);
    verify(filter).skipReason(asked.capture(), any());
    assertEquals(
        new WebhookPayload.PullRequest(
            PR,
            "Title",
            new WebhookPayload.Head("newer", "feature"),
            new WebhookPayload.Base("base", "main"),
            new WebhookPayload.User("dev", 0),
            "Body",
            true,
            List.of()),
        asked.getValue());
  }

  /** The labels the filter is handed when it asks for them. */
  private Collection<String> labelsAsked() {
    ArgumentCaptor<Supplier<? extends Collection<String>>> asked = ArgumentCaptor.captor();
    verify(filter).skipReason(any(), asked.capture());
    return asked.getValue().get();
  }

  @Test
  void theLabelGatesReadTheLabelsFromGitHub() {
    when(labels.currentLabels(AUTH, OWNER, REPO, PR)).thenReturn(Optional.of(List.of("wip")));

    rerunOf(session(EVENT));

    verify(labels, never()).currentLabels(anyLong(), any(), any(), anyInt());
    assertEquals(List.of("wip"), labelsAsked());
  }

  @Test
  void labelsThatCannotBeReadDecideNothing() {
    when(labels.currentLabels(AUTH, OWNER, REPO, PR)).thenReturn(Optional.empty());

    rerunOf(session(EVENT));

    assertThrows(IllegalStateException.class, this::labelsAsked);
  }
}
