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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions;
import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions.Interrupted;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSessionPersistence;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient.IssueComment;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.PullRequestComment;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse.User;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

/** What an interrupted review left on the pull request, read from GitHub (#1879). */
class InterruptedRoundsTest {

  private static final String AUTH = "Bearer t";
  private static final String BOT = "thrillhousebot[bot]";
  private static final BotIdentity IDENTITY = BotIdentity.of(BOT);
  private static final String HEAD = "abc123";
  private static final Instant STARTED = Instant.parse("2026-12-22T10:00:00.700Z");
  private static final String WHILE_IT_RAN = "2026-12-22T10:05:00Z";

  private final ReviewSessionPersistence persistence = mock(ReviewSessionPersistence.class);
  private final InterruptedSessions sessions = mock(InterruptedSessions.class);
  private final ReviewListing listing = mock(ReviewListing.class);
  private final GitHubReviewClient reviewClient = mock(GitHubReviewClient.class);
  private final GitHubCommentClient commentClient = mock(GitHubCommentClient.class);
  private final LeftOverCheckRuns checkRuns = mock(LeftOverCheckRuns.class);
  private final ObjectMapper mapper = TestMappers.strict();
  private final InterruptedRounds rounds =
      new InterruptedRounds(
          persistence, sessions, listing, reviewClient, commentClient, checkRuns, IDENTITY, mapper);

  private final ReviewResponse.Finding threaded = finding("Leak", 3);
  private final ReviewResponse.Finding unposted = finding("Race", 40);

  @BeforeEach
  void nothingOnGitHub() {
    onGitHub(List.of(), List.of());
    when(sessions.nextEndedStart(any())).thenReturn(Optional.empty());
    when(checkRuns.startOf(any(), any())).thenReturn(Optional.empty());
  }

  private void onGitHub(
      List<GitHubReviewClient.ReviewResponse> reviews, List<PullRequestComment> comments) {
    when(listing.list(any(), any(), any(), anyInt())).thenReturn(reviews);
    when(reviewClient.listPullRequestComments(any(), any(), any(), any(), anyInt()))
        .thenReturn(comments);
  }

  private static ReviewResponse.Finding finding(String title, int line) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("high")
        .file("src/A.java")
        .line(line)
        .title(title)
        .description(title + " description")
        .build();
  }

  private static GitHubReviewClient.ReviewResponse review(
      Consumer<GitHubReviewClient.ReviewResponse.Builder> change) {
    var review =
        GitHubReviewClient.ReviewResponse.builder(1)
            .user(new User(BOT))
            .state("CHANGES_REQUESTED")
            .body("Two findings block.")
            .commitId(HEAD)
            .submittedAt(WHILE_IT_RAN);
    change.accept(review);
    return review.build();
  }

  private PullRequestComment thread(ReviewResponse.Finding finding) {
    return PullRequestComment.builder(9)
        .path(finding.file())
        .originalCommitId(HEAD)
        .createdAt(WHILE_IT_RAN)
        .user(new User(BOT))
        .body(
            "<!-- thrillhousebot:finding=1 key="
                + SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title())
                + " -->")
        .build();
  }

  private String stored(ReviewResponse.Finding... findings) {
    return mapper.writeValueAsString(
        ReviewResponse.builder()
            .findings(List.of(findings))
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "gone", null)))
            .build());
  }

  private static Interrupted interrupted(String response) {
    return new Interrupted(
        5, "id-5", TestScopes.scope("o/r"), "o/r", 7, HEAD, STARTED, "event", response);
  }

  private static ReviewOrchestrator.ReviewRequest request(boolean manual, String rerunOf) {
    return ReviewOrchestrator.ReviewRequest.builder("o", "r", 7)
        .installationId(TestScopes.INSTALLATION_ID)
        .repositoryId(TestScopes.repositoryId("o/r"))
        .defaultBranch("main")
        .manualTrigger(manual)
        .rerunOf(rerunOf)
        .build();
  }

  private String recorded() {
    var response = ArgumentCaptor.forClass(String.class);
    verify(sessions).recordPosted(eq(5L), response.capture());
    return response.getValue();
  }

  private void assertNothingRecorded(InterruptedRounds.Posted posted) {
    assertFalse(posted.hasVerdict());
    verify(sessions, never()).recordPosted(anyLong(), any());
  }

  @ParameterizedTest
  @CsvSource({"true,command", "false,event"})
  void aReviewIsStoredWithWhatStartedIt(boolean manual, String startedBy) {
    var session = new ReviewSession();

    assertTrue(rounds.open(session, request(manual, null)));

    verify(persistence).create(session);
    assertEquals(startedBy, session.getStartedBy());
    verifyNoInteractions(sessions);
  }

  @Test
  void aRerunIsStoredByItsClaimAndRefusedWithoutOne() {
    var session = new ReviewSession();
    when(sessions.claim(session, "id-5")).thenReturn(true, false);

    assertTrue(rounds.open(session, request(false, "id-5")));
    assertFalse(rounds.open(session, request(false, "id-5")));

    verifyNoInteractions(persistence);
  }

  @Test
  void theResultIsStoredOnTheRowAlone() {
    var session = new ReviewSession();
    session.id = 5L;
    session.setAiResponseJson("{}");
    ArgumentCaptor<Consumer<ReviewSession>> change = ArgumentCaptor.captor();

    rounds.storeResult(session);

    verify(persistence).update(eq(5L), change.capture());
    var row = new ReviewSession();
    row.setStatus(ReviewSession.STATUS_IN_PROGRESS);
    change.getValue().accept(row);
    assertEquals("{}", row.getAiResponseJson());
    assertEquals(ReviewSession.STATUS_IN_PROGRESS, row.getStatus());
  }

  @Test
  void aResultThatCannotBeStoredDoesNotStopTheReview() {
    var session = new ReviewSession();
    session.id = 5L;
    doThrow(new IllegalStateException("database down")).when(persistence).update(anyLong(), any());

    assertDoesNotThrow(() -> rounds.storeResult(session));
  }

  @Test
  void gitHubIsNotAskedWhenNoReviewWasInterrupted() {
    when(sessions.unsettled(any(), anyInt())).thenReturn(List.of());

    rounds.settle(AUTH, request(false, null));

    verifyNoInteractions(listing, reviewClient);
  }

  @Test
  void everyInterruptedReviewIsSettledFromOneRead() {
    when(sessions.unsettled(TestScopes.scope("o/r"), 7))
        .thenReturn(List.of(interrupted(stored(threaded)), interrupted(stored(threaded))));
    onGitHub(List.of(), List.of(thread(threaded)));

    rounds.settle(AUTH, request(false, null));

    verify(listing).list(AUTH, "o", "r", 7);
    verify(sessions, times(2)).recordPosted(eq(5L), anyString());
  }

  @Test
  void aFailedReadReachesTheReview() {
    when(sessions.unsettled(any(), anyInt())).thenReturn(List.of(interrupted(stored(threaded))));
    when(listing.list(any(), any(), any(), anyInt())).thenThrow(new IllegalStateException("down"));
    var request = request(false, null);

    assertThrows(IllegalStateException.class, () -> rounds.settle(AUTH, request));
  }

  @ParameterizedTest
  @ValueSource(strings = {"APPROVED", "CHANGES_REQUESTED", "COMMENTED", "DISMISSED"})
  void aPostedReviewKeepsTheWholeRound(String state) {
    onGitHub(List.of(review(r -> r.state(state))), List.of());
    var whole = stored(threaded, unposted);

    var posted = rounds.settle(AUTH, interrupted(whole));

    assertEquals(state, posted.verdict());
    assertTrue(posted.hasVerdict());
    assertEquals(whole, recorded());
  }

  @Test
  void anApprovalNeedsNoBody() {
    onGitHub(List.of(review(r -> r.state("APPROVED").body(""))), List.of());

    assertEquals("APPROVED", rounds.settle(AUTH, interrupted(stored())).verdict());
  }

  @Test
  void theNewestVerdictCounts() {
    onGitHub(
        List.of(review(r -> r.state("COMMENTED")), review(r -> r.state("APPROVED"))), List.of());

    assertEquals("APPROVED", rounds.settle(AUTH, interrupted(stored())).verdict());
  }

  @Test
  void whatAnInterruptedReviewPostedCanBeAskedWithoutRecordingIt() {
    onGitHub(List.of(review(r -> {})), List.of(thread(threaded)));
    assertEquals(
        "CHANGES_REQUESTED", rounds.postedBy(AUTH, interrupted(stored(threaded))).verdict());

    onGitHub(List.of(), List.of(thread(threaded)));
    assertNothingRecorded(rounds.postedBy(AUTH, interrupted(stored(threaded))));
  }

  @Test
  void aPostedReviewWhoseResultWasNotStoredIsARoundThatCouldNotBeRead() {
    onGitHub(List.of(review(r -> {})), List.of());

    rounds.settle(AUTH, interrupted(null));

    assertEquals(SummaryCall.RESULT_NOT_STORED, recorded());
  }

  @Test
  void aReviewThatIsNotTheInterruptedOnesIsNoVerdict() {
    onGitHub(
        List.of(
            review(r -> r.state("PENDING")),
            review(r -> r.state("COMMENTED").body("")),
            review(r -> r.state("COMMENTED").body(null)),
            review(r -> r.user(new User("dev"))),
            review(r -> r.user(null)),
            review(r -> r.commitId("other")),
            review(r -> r.submittedAt("2026-12-22T09:59:59Z")),
            review(r -> r.submittedAt("not a time")),
            review(r -> r.submittedAt(null))),
        List.of());

    assertNothingRecorded(rounds.settle(AUTH, interrupted(stored(threaded))));
  }

  @Test
  void aReviewInTheSecondTheSessionStartedIsIts() {
    onGitHub(List.of(review(r -> r.submittedAt("2026-12-22T10:00:00Z"))), List.of());

    assertTrue(rounds.settle(AUTH, interrupted(stored(threaded))).hasVerdict());
  }

  @Test
  void aReviewPostedOnceTheNextOneStartedIsNotTheInterruptedOnes() {
    onGitHub(List.of(review(r -> {})), List.of());
    when(sessions.nextEndedStart(any()))
        .thenReturn(Optional.of(Instant.parse("2026-12-22T10:03:59Z")));

    assertNothingRecorded(rounds.settle(AUTH, interrupted(stored(threaded))));
  }

  @Test
  void withoutAVerdictOnlyTheFindingsWithAThreadAreKept() {
    onGitHub(List.of(), List.of(thread(threaded)));

    var posted = rounds.settle(AUTH, interrupted(stored(threaded, unposted)));

    assertNull(posted.verdict());
    var kept = mapper.readValue(recorded(), ReviewResponse.class);
    assertEquals(List.of(threaded), kept.findings());
    // Nobody has read what this round said of earlier findings.
    assertEquals(List.of(), kept.previousFindingsStatus());
  }

  @ParameterizedTest
  @ValueSource(strings = {"null", "{", "{\"findings\":[]}"})
  void aResultWithNoFindingToLookForRecordsNothing(String response) {
    onGitHub(List.of(), List.of(thread(threaded)));

    assertNothingRecorded(rounds.settle(AUTH, interrupted(response)));
  }

  @Test
  void aReviewKilledBeforeItHadAResultRecordsNothing() {
    onGitHub(List.of(), List.of(thread(threaded)));

    assertNothingRecorded(rounds.settle(AUTH, interrupted(null)));
  }

  /** An earlier round's thread of the same finding, which a later round had closed. */
  @Test
  void aThreadAnEarlierRoundOpenedIsNotThisReviews() {
    var own = thread(threaded).toBuilder();
    onGitHub(
        List.of(),
        List.of(
            own.originalCommitId("earlier").build(),
            own.originalCommitId(null).build(),
            // On this head too, by the round before this one.
            own.originalCommitId(HEAD).createdAt("2026-12-22T09:59:59Z").build(),
            own.createdAt(null).build()));

    assertNothingRecorded(rounds.settle(AUTH, interrupted(stored(threaded))));
  }

  private void checkRunCreated(String at) {
    when(checkRuns.startOf(AUTH, interrupted(stored(threaded))))
        .thenReturn(Optional.of(Instant.parse(at)));
  }

  /** The session says 10:00:00 by this host's clock, which is 40 seconds ahead, then behind. */
  @ParameterizedTest
  @CsvSource({
    "2026-12-22T09:59:21Z,2026-12-22T09:59:50Z,",
    "2026-12-22T10:00:41Z,2026-12-22T10:06:40Z,2026-12-22T10:06:00Z"
  })
  void aDifferenceBetweenTheClocksDoesNotHideWhatWasPosted(
      String checkRun, String posted, Instant nextStart) {
    checkRunCreated(checkRun);
    when(sessions.nextEndedStart(any())).thenReturn(Optional.ofNullable(nextStart));
    onGitHub(List.of(), List.of(thread(threaded).toBuilder().createdAt(posted).build()));

    rounds.settle(AUTH, interrupted(stored(threaded)));

    assertEquals(List.of(threaded), mapper.readValue(recorded(), ReviewResponse.class).findings());
  }

  /**
   * What a review before this one posted late, on the same head: the approval it held until CI was
   * green, or the review it posted right before it was killed. This host's clock is in step with
   * GitHub's, ahead, and behind.
   */
  @ParameterizedTest
  @CsvSource({
    "2026-12-22T10:00:01Z,2026-12-22T09:59:58Z",
    "2026-12-22T09:59:21Z,2026-12-22T09:59:18Z",
    "2026-12-22T10:00:41Z,2026-12-22T10:00:38Z"
  })
  void whatAnEarlierReviewPostedLateIsNotThisOnes(String checkRun, String posted) {
    checkRunCreated(checkRun);
    onGitHub(
        List.of(
            review(r -> r.state("APPROVED").body("").submittedAt(posted)),
            review(r -> r.submittedAt(posted))),
        List.of(thread(threaded).toBuilder().createdAt(posted).build()));

    assertNothingRecorded(rounds.settle(AUTH, interrupted(stored(threaded))));
  }

  /** With no check run to tell, the session's own start does. */
  @Test
  void withoutItsCheckRunAReviewOpensAtItsOwnStart() {
    onGitHub(
        List.of(review(r -> r.state("APPROVED").submittedAt("2026-12-22T09:59:58Z"))), List.of());

    assertNothingRecorded(rounds.settle(AUTH, interrupted(stored(threaded))));
  }

  private static IssueComment comment(String login, String createdAt, String body) {
    return new IssueComment(4, body, new User(login), "NONE", createdAt, null);
  }

  private static String refusedReview() {
    return ReadBackMarkers.REFUSED_REVIEW + "\nGitHub refused the review.\n\nTwo block.";
  }

  private void conversation(IssueComment... comments) {
    when(commentClient.listComments(any(), any(), any(), any(), anyInt()))
        .thenReturn(List.of(comments));
  }

  @ParameterizedTest
  @ValueSource(strings = {"\n", "\r\n"})
  void aVerdictGitHubRefusedAsAReviewCountsAsPosted(String lineEnd) {
    conversation(comment(BOT, WHILE_IT_RAN, refusedReview().replace("\n", lineEnd)));

    var posted = rounds.settle(AUTH, interrupted(stored(threaded, unposted)));

    assertTrue(posted.hasVerdict());
    assertEquals(stored(threaded, unposted), recorded());
  }

  @Test
  void anotherCommentIsNoRefusedReview() {
    conversation(
        comment("dev", WHILE_IT_RAN, refusedReview()),
        comment(BOT, "2026-12-22T09:00:00Z", refusedReview()),
        comment(BOT, null, refusedReview()),
        comment(BOT, WHILE_IT_RAN, "Quoting: " + refusedReview()),
        // How such a comment opened before it had a marker.
        comment(
            BOT,
            WHILE_IT_RAN,
            ReviewPublisher.reviewRefusedNote(BrandChrome.proseName(IDENTITY)) + "\n\nTwo."),
        comment(BOT, WHILE_IT_RAN, null),
        new IssueComment(4, refusedReview(), null, "NONE", WHILE_IT_RAN, null));

    assertNothingRecorded(rounds.settle(AUTH, interrupted(stored(threaded))));
  }

  @Test
  void someoneElsesThreadIsNoFindingOfTheBots() {
    onGitHub(List.of(), List.of(thread(threaded).toBuilder().user(new User("dev")).build()));

    assertNothingRecorded(rounds.settle(AUTH, interrupted(stored(threaded))));
  }
}
