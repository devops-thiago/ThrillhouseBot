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
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLException;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.PullRequestComment;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse.User;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService.ThreadRef;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;

/** What becomes of the threads of the findings a round closed, and what the next must retry. */
class AddressedThreadsTest {

  private static final String AUTH = "auth";
  private static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));
  private static final ReviewResponse.Finding FIRST = finding(1, "First secret title");
  private static final ReviewResponse.Finding SECOND = finding(2, "Second secret title");
  private static final List<ReviewResult.PreviousFindingStatus> BOTH_RESOLVED =
      List.of(
          new ReviewResult.PreviousFindingStatus(1, "resolved", "fixed"),
          new ReviewResult.PreviousFindingStatus(2, "resolved", "fixed"));
  private static final ReviewOrchestrator.ReviewRequest REQUEST =
      ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 5)
          .commitSha("sha")
          .prTitle("t")
          .prDescription("")
          .baseSha("base")
          .defaultBranch("main")
          .installationId(1L)
          .repositoryId(TestScopes.REPOSITORY_ID)
          .build();

  private final ReviewThreadService service = mock(ReviewThreadService.class);
  private final AddressedThreads threads =
      new AddressedThreads(service, new FollowUpAnalyzer(TestMappers.strict()), BOT);

  private static ReviewResponse.Finding finding(int line, String title) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .file("src/A.java")
        .line(line)
        .title(title)
        .description("d")
        .build();
  }

  private static String key(ReviewResponse.Finding finding) {
    return FindingLedger.Subject.of(finding).key();
  }

  private static PullRequestComment root(long id, ReviewResponse.Finding finding) {
    return PullRequestComment.builder(id)
        .path(finding.file())
        .body(SuggestionFormatter.findingMarker(1, finding.file(), finding.line(), finding.title()))
        .user(new User("thrillhousebot[bot]"))
        .build();
  }

  private static final InlineComments POSTED =
      new InlineComments(List.of(root(100L, FIRST), root(200L, SECOND)), true);

  private Set<String> withoutDiff = Set.of();

  private AddressedThreads.Outcome resolve(
      InlineComments comments,
      List<ReviewResult.PreviousFindingStatus> statuses,
      AddressedThreads.Left... left) {
    return threads.resolve(
        AUTH,
        REQUEST,
        new AddressedThreads.Closes(
            List.of(FIRST, SECOND), comments, statuses, List.of(left), withoutDiff),
        root -> {});
  }

  private void openThreads() {
    when(service.threadsByRootComment(AUTH, "owner", "repo", 5))
        .thenReturn(Map.of(100L, new ThreadRef("T1", false), 200L, new ThreadRef("T2", false)));
  }

  private static GitHubGraphQLException refusal(String type) {
    var errors = JsonNodeFactory.instance.arrayNode();
    errors.addObject().put("message", "refused").put("type", type);
    return GitHubGraphQLException.from(errors);
  }

  @Test
  void theRoundLogsTheKeysOfTheFindingsWhoseThreadsItResolvedAndNoneOfTheirText() {
    openThreads();
    when(service.resolve(any(), any())).thenReturn(true);

    try (var log = CapturedLog.of(AddressedThreads.class)) {
      resolve(POSTED, BOTH_RESOLVED);

      var lines = log.at(Level.INFO);
      assertEquals(1, lines.size());
      assertTrue(lines.getFirst().contains(key(FIRST) + ", " + key(SECOND)), lines.getFirst());
      assertFalse(lines.getFirst().contains("secret title"), lines.getFirst());
    }
  }

  private static final List<ReviewResult.PreviousFindingStatus> FIRST_SUPERSEDED =
      List.of(new ReviewResult.PreviousFindingStatus(1, "superseded", "left the diff"));

  /** The first one the effective previous round's own finding, the second an older round's. */
  private static final List<ReviewResult.PreviousFindingStatus> BOTH_SUPERSEDED =
      List.of(
          FIRST_SUPERSEDED.getFirst(),
          new ReviewResult.PreviousFindingStatus(
              FollowUpAnalyzer.EARLIER_ROUND_ID,
              "superseded",
              "left the diff",
              new ReviewResult.EarlierRound(SECOND, 200L)));

  /** The effective previous round's own finding, as an older round's always was (#1761). */
  @Test
  void aFindingWhoseCodeLeftTheDiffHasItsThreadResolvedWhicheverRoundRaisedIt() {
    openThreads();
    when(service.resolve(any(), any())).thenReturn(true);

    resolve(POSTED, BOTH_SUPERSEDED);

    verify(service).resolve(AUTH, "T1");
    verify(service).resolve(AUTH, "T2");
  }

  private static FileDiff.Builder file(String name, String status) {
    return FileDiff.builder(name).status(status);
  }

  /** That its code is not in the diff says nothing where there is none, so the thread stays. */
  @Test
  void aSupersededFindingsThreadStaysOpenOnAFileWithoutADiffWhicheverRoundRaisedIt() {
    openThreads();
    when(service.resolve(any(), any())).thenReturn(true);
    withoutDiff = AddressedThreads.withoutDiff(List.of(file("src/A.java", "modified").build()));

    assertEquals(AddressedThreads.Outcome.NONE, resolve(POSTED, BOTH_SUPERSEDED));
    verify(service, never()).resolve(any(), any());

    resolve(POSTED, BOTH_RESOLVED);
    verify(service).resolve(AUTH, "T1");
    verify(service).resolve(AUTH, "T2");
  }

  @Test
  void aFileWithoutADiffIsKnownByItsOldNameToo() {
    assertEquals(
        Set.of("src/A.java", "src/B.java", "src/Old.java"),
        AddressedThreads.withoutDiff(
            List.of(
                file("src/A.java", "modified").build(),
                file("src/B.java", "renamed").previousFilename("src/Old.java").build(),
                file("src/Gone.java", "removed").build(),
                file("src/Shown.java", "modified").patch("@@ -1 +1 @@\n-a\n+b").build())));
  }

  /** A finding that names no file, closed as superseded, is resolved as any other. */
  @Test
  void aSupersededFindingWithNoFileIsNotTakenForOneWithoutADiff() {
    var statuses = List.of(FIRST_SUPERSEDED.getFirst());
    withoutDiff = Set.of("src/A.java");
    var noFile = FIRST.toBuilder().file(null).build();

    try (var log = CapturedLog.of(AddressedThreads.class)) {
      threads.resolve(
          AUTH,
          REQUEST,
          new AddressedThreads.Closes(
              List.of(noFile), InlineComments.NONE, statuses, List.of(), withoutDiff),
          root -> {});

      assertEquals(1, notFound(log).size());
    }
  }

  @Test
  void aSupersededFindingsThreadIsRetriedAndItsRefusedRootHiddenAsTheOthersAre() {
    assertEquals(
        Set.of(key(FIRST)), resolve(InlineComments.UNREAD, FIRST_SUPERSEDED).unresolvedKeys());

    when(service.threadsByRootComment(AUTH, "owner", "repo", 5))
        .thenReturn(Map.of(100L, new ThreadRef("T1", false, "ROOT1")));
    when(service.resolve(AUTH, "T1")).thenThrow(refusal("FORBIDDEN"));

    var refused = resolve(POSTED, FIRST_SUPERSEDED);

    assertEquals(List.of("ROOT1"), refused.refusedRoots());
    assertEquals(Set.of(), refused.unresolvedKeys());
  }

  /** The one line that names closed findings with no thread, or none (#1761). */
  private static List<String> notFound(CapturedLog log) {
    return log.at(Level.INFO).stream().filter(line -> line.startsWith("No review thread")).toList();
  }

  @Test
  void theClosedFindingsWithNoThreadAreNamedByPathLineAndStatusOnOneLine() {
    var forged = finding(3, "Third secret title").toBuilder().file("src/B\nC.java").build();
    var statuses =
        List.of(
            FIRST_SUPERSEDED.getFirst(),
            new ReviewResult.PreviousFindingStatus(2, "unresolved", "n"),
            new ReviewResult.PreviousFindingStatus(
                FollowUpAnalyzer.EARLIER_ROUND_ID,
                "justified",
                "n",
                new ReviewResult.EarlierRound(forged, null)));

    try (var log = CapturedLog.of(AddressedThreads.class)) {
      resolve(InlineComments.NONE, statuses);

      assertEquals(
          List.of(
              "No review thread found for 2 closed finding(s) on owner/repo #5:"
                  + " src/A.java:1 (superseded), src/B C.java:3 (justified)"),
          notFound(log));
    }
  }

  /** Its comment is there, and GitHub lists no thread for it. */
  @Test
  void aClosedFindingWhoseCommentHasNoThreadIsNamedToo() {
    when(service.threadsByRootComment(AUTH, "owner", "repo", 5))
        .thenReturn(Map.of(200L, new ThreadRef("T2", true)));

    try (var log = CapturedLog.of(AddressedThreads.class)) {
      resolve(POSTED, BOTH_RESOLVED, new AddressedThreads.Left("aaaa0001", Set.of(300L)));

      assertEquals(
          List.of(
              "No review thread found for 1 closed finding(s) on owner/repo #5:"
                  + " src/A.java:1 (resolved)"),
          notFound(log));
    }
  }

  @Test
  void aThreadNotFoundIsNamedInTheRoundThatClosedItsFindingAndNotByTheRetries() {
    try (var log = CapturedLog.of(AddressedThreads.class)) {
      resolve(InlineComments.UNREAD, FIRST_SUPERSEDED);
      assertEquals(
          List.of(
              "No review thread found for 1 closed finding(s) on owner/repo #5, whose review"
                  + " comments could not all be read: src/A.java:1 (superseded)"),
          notFound(log));

      resolve(InlineComments.UNREAD, List.of(), new AddressedThreads.Left(key(FIRST), Set.of()));

      assertEquals(1, notFound(log).size());
    }
  }

  @Test
  void aThreadGitHubDidNotConfirmOrThrottledIsWorthAnotherTry() {
    openThreads();
    when(service.resolve(AUTH, "T1")).thenReturn(false);
    when(service.resolve(AUTH, "T2")).thenThrow(refusal("RATE_LIMITED"));

    var outcome = resolve(POSTED, BOTH_RESOLVED);

    assertEquals(Set.of(key(FIRST), key(SECOND)), outcome.unresolvedKeys());
  }

  @Test
  void aRefusalThatWouldBeRepeatedIsNotTriedAgain() {
    openThreads();
    when(service.resolve(AUTH, "T1")).thenThrow(refusal("FORBIDDEN"));
    when(service.resolve(AUTH, "T2")).thenReturn(true);

    assertEquals(Set.of(), resolve(POSTED, BOTH_RESOLVED).unresolvedKeys());
  }

  @Test
  void aFailureLeavesTheThreadsNotTriedYetForTheNextRound() {
    openThreads();
    when(service.resolve(AUTH, "T1")).thenThrow(new IllegalStateException("connection reset"));

    var outcome = resolve(POSTED, BOTH_RESOLVED);

    assertEquals(Set.of(key(FIRST), key(SECOND)), outcome.unresolvedKeys());
    verify(service, never()).resolve(AUTH, "T2");
  }

  @Test
  void aFailedListingLeavesEveryClosedFindingForTheNextRound() {
    when(service.threadsByRootComment(any(), any(), any(), anyInt()))
        .thenThrow(new IllegalStateException("graphql down"));

    assertEquals(Set.of(key(FIRST), key(SECOND)), resolve(POSTED, BOTH_RESOLVED).unresolvedKeys());
  }

  /** A finding with no thread in a complete read has none; in a failed read it may have one. */
  @Test
  void aThreadNotLookedForIsNotTakenForNoThread() {
    assertEquals(Set.of(), resolve(InlineComments.NONE, BOTH_RESOLVED).unresolvedKeys());
    assertEquals(
        Set.of(key(FIRST), key(SECOND)),
        resolve(InlineComments.UNREAD, BOTH_RESOLVED).unresolvedKeys());
    verifyNoInteractions(service);
  }

  /** Past the page limit every read is cut off, so a second look is the last one. */
  @Test
  void aReadThatIsCutOffIsLookedAtAgainOnceAndAFailedOneUntilItWorks() {
    var cutOff = new InlineComments(List.of(root(900L, finding(9, "Other"))), false);
    var left = new AddressedThreads.Left(key(FIRST), Set.of());

    assertEquals(Set.of(key(FIRST), key(SECOND)), resolve(cutOff, BOTH_RESOLVED).unresolvedKeys());
    assertEquals(Set.of(), resolve(cutOff, List.of(), left).unresolvedKeys());
    assertEquals(
        Set.of(key(FIRST)), resolve(InlineComments.UNREAD, List.of(), left).unresolvedKeys());
  }

  @Test
  void aThreadStillOpenIsWarnedAboutOnlyInTheRoundThatClosedItsFinding() {
    try (var log = CapturedLog.of(AddressedThreads.class)) {
      resolve(InlineComments.UNREAD, BOTH_RESOLVED);
      assertEquals(1, log.at(Level.WARNING).size());

      resolve(
          InlineComments.UNREAD,
          List.of(),
          new AddressedThreads.Left(key(FIRST), Set.of()),
          new AddressedThreads.Left(key(SECOND), Set.of()));
      assertEquals(1, log.at(Level.WARNING).size());
    }
  }

  @Test
  void whatAnEarlierCloseLeftIsTriedOnEveryThreadOfItsFinding() {
    openThreads();
    when(service.resolve(any(), any())).thenReturn(true);

    var outcome =
        resolve(
            POSTED,
            List.of(),
            new AddressedThreads.Left("aaaa0001", Set.of(100L, 200L, 300L)),
            new AddressedThreads.Left("bbbb0002", Set.of()));

    verify(service).resolve(AUTH, "T1");
    verify(service).resolve(AUTH, "T2");
    assertTrue(outcome.unresolvedKeys().isEmpty());
  }

  @Test
  void aStatusThatNamesNoFindingOfTheRoundHasNoThread() {
    var statuses =
        List.of(
            new ReviewResult.PreviousFindingStatus(0, "resolved", "n"),
            new ReviewResult.PreviousFindingStatus(3, "superseded", "n"),
            new ReviewResult.PreviousFindingStatus(1, "unresolved", "n"));

    assertEquals(Set.of(), resolve(InlineComments.UNREAD, statuses).unresolvedKeys());
    verifyNoInteractions(service);
  }
}
