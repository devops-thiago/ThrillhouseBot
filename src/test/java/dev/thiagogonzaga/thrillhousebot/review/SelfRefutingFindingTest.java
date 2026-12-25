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

import static dev.thiagogonzaga.thrillhousebot.review.FollowUpRounds.finding;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerifier;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.review.ai.TestResponseCaps;
import dev.thiagogonzaga.thrillhousebot.review.ai.TruncatedResponseSalvager;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #1718: a finding whose description works its own case through and ends on "the code is correct,
 * but could benefit from a comment" is dropped before the second pass, as one that says "no defect"
 * is. Every other ending stays for the second pass to judge.
 */
class SelfRefutingFindingTest {

  private static final String FILE =
      "client/runtime/src/main/java/dev/omatheusmesmo/qlawkus/tool/shell/JobOutputFile.java";

  private static final String TITLE =
      "read() channel.position calculation may underflow when start < dropped";

  /** The analysis of the posted finding, up to its last sentence. */
  private static final String ANALYSIS =
      "In read() at line 91, `channel.position(start - dropped)` is called after adjusting start to"
          + " dropped if start was in the dropped region (lines 83-86). However, if start =="
          + " dropped, the position is 0 which is correct. But the calculation `start - dropped`"
          + " when start was originally < dropped and then set to dropped becomes `dropped - dropped"
          + " = 0`, which is correct. ";

  private static final String ENDING =
      "The code is actually correct but the logic is subtle and could benefit from a comment.";

  /** The finding as omatheusmesmo/Qlawkus pull request 1021 got it, word for word. */
  private static final ReviewResponse.Finding POSTED =
      finding("low", "medium", FILE, 91, TITLE, ANALYSIS + ENDING);

  private final FindingVerifier verifier = mock(FindingVerifier.class);
  private FindingVerificationService service;

  @BeforeEach
  void setUp() {
    var config = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    when(config.review()).thenReturn(review);
    // Off, so that what is left is what the screen in front of the call kept.
    when(review.verifierEnabled()).thenReturn(false);
    service =
        new FindingVerificationService(
            verifier,
            config,
            TestMappers.strict(),
            mock(ReviewTokenLedger.class),
            new TruncatedResponseSalvager(TestMappers.strict()),
            TestResponseCaps.defaults());
  }

  private ReviewResponse screened(ReviewResponse response) {
    return service.verify(1L, response, "diff", "stack", "");
  }

  private List<ReviewResponse.Finding> kept(ReviewResponse.Finding... findings) {
    return screened(ReviewResponse.builder().findings(List.of(findings)).build()).findings();
  }

  private static ReviewResponse.Finding described(String description) {
    return finding("low", "medium", FILE, 91, TITLE, description);
  }

  private void assertKept(ReviewResponse.Finding finding) {
    assertEquals(List.of(finding), kept(finding), finding.toString());
  }

  @Test
  void thePostedFindingIsDroppedAndNoLongerCounted() {
    var response =
        ReviewResponse.builder()
            .findings(List.of(POSTED))
            .summary(ReviewResponse.Summary.builder().totalFindings(1).low(1).build())
            .build();

    var result = screened(response);

    assertEquals(List.of(), result.findings());
    assertEquals(0, result.summary().totalFindings());
    assertEquals(0, result.summary().low());
    verifyNoInteractions(verifier);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The code is correct but could benefit from a comment.",
        "The code is correct, but could benefit from a clarifying comment.",
        "The code is correct, but it could benefit from a short comment.",
        "So the implementation is correct, but it is subtle and would benefit from a comment.",
        "Thus, the logic is in fact correct, but would benefit from an explanatory comment.",
        "In fact, the calculation is correct but it would benefit from a brief comment.",
        "However, the behavior is actually correct, but could benefit from an inline comment.",
        "Thus the behaviour is correct but the logic is subtle and would benefit from a comment.",
      })
  void theClosedListOfEndingsIsDropped(String ending) {
    assertEquals(List.of(), kept(described(ANALYSIS + ending)));
    assertEquals(List.of(), kept(described(ending + "  ")), "alone");
    assertEquals(
        List.of(), kept(finding("medium", "low", FILE, 91, TITLE, ANALYSIS + ending)), "medium");
  }

  /** The last sentences of findings posted on real pull requests, none of which is a retraction. */
  private static final String POSTED_ENDINGS =
      """
      The code is correct; the javadoc sentence is a false statement about the very behavior this PR added.
      The runtime behavior is correct; the stated condition does not match the implemented one.
      The operator-facing documentation is correct; only these two new comments contradict it.
      The code is right; the comment is the defect.
      The code is fine; the comment is the false statement.
      The behavior itself is fine; comment and code just disagree about when this method runs.
      The code behavior (first-report-wins) is correct and tested; only the comment is inaccurate.
      The code is right and the test agrees with it; the comment states the opposite of what the code, the test, and the acceptance criterion all say.
      So the behavior is right and the comment states the opposite of what `ordered()` returns; a maintainer reading the comment alone would expect the sickest patient second from the top.
      The code is the safer side; the description is a stale statement about the feature that a maintainer reading only it would rely on.
      The test waitlistOrdersHighestAcuityFirst passes because the code is right and only the comment is wrong.
      The registration into NOTICE_OPENINGS is correct, and the CHANGELOG.md entry describes the two per-verb headings accurately; only the PR description contradicts the implemented code.
      This is the dimension-4 false-statement class: the doc is demonstrably wrong even though the code beside it is correct.
      The statement is false as written even though the code itself is correct and deliberate.
      The implemented behavior is intentional and the CHANGELOG.md records it correctly, but the PR description's mechanism and behavior claim are both factually wrong as written.
      The takeOut javadoc in the same file states this correctly, so a maintainer reading the whole block gets two answers.
      The current implementation is functionally correct but has a performance issue: it holds the lock during `Files.createDirectories`, process creation, and other I/O.
      The code handles null correctly via `Optional.ofNullable` in the `cardMessageId()` accessor (line 95), but the type declaration does not match the documented contract.
      The session snapshot in bySession is still updated correctly, so /context shows the right total, but the once-per-turn notice would underreport.
      The parseOperation() method correctly handles case-insensitivity by converting input to uppercase, so the functionality works, but the user-facing error message is inconsistent with the actual enum constant names.
      The only consumer in this diff filters again on the flag, so behavior is currently correct, but any future consumer trusting the approvedProposals name would schedule and export rejected talks.
      The current end-to-end output happens to be correct only because that one consumer re-derives the predicate.
      The `persist` method at line 144 correctly catches `IOException | RuntimeException`.
      The createEvent method correctly validates the timezone before any Google call (lines 100-103).
      The scriptsOf method correctly uses NOFOLLOW_LINKS to detect symlinks, but deleteTree does not.
      The `chat` endpoint (line 108-112) correctly uses `.runSubscriptionOn(Infrastructure.getDefaultWorkerPool())`; `chatWithAttachments` should do the same.
      The process group kill already terminated the shell, so the subsequent destroyForcibly calls are redundant (harmless but unnecessary work).
      The second stub overrides the first; the duplication is harmless but unnecessary.
      The mismatch is harmless in effect (the retries are bounded and the same end state results), which is why this stays low.
      On CI this is harmless because `RUNNER_TEMP` is provided and cleaned by the runner, but local runs leave behind `/tmp/...` directories containing container logs.
      It can be removed or kept as a harmless final confirmation; the suggestion removes it to avoid duplicate work.
      Suggesting a schema-ensure step in the constructor; CREATE TABLE IF NOT EXISTS is harmless even if the table is later provisioned externally.
      This is likely an oversight when copying the workflow; both commits resolve to the v5 tag and are functionally safe, but diverging pinned commits across workflows creates a maintenance burden.
      Not a bug, but the guard is unnecessary and could be removed for consistency.
      This is not a bug in the test - it correctly validates the new behavior - but it documents the regression: the DNS-rebinding scenario is no longer covered by any test.
      This is a UX discrepancy, not a correctness failure - the final DEGRADED line correctly separates refused count - but it may confuse operators watching the gauge during a long backfill.
      This is a minor inefficiency, not a correctness issue.
      This is a minor readability concern.
      No change required now; this is a maintenance observation.
      Adding comments would improve maintainability.
      Impact is confined to test launch mode and fails in the safe direction (it refuses rather than allows), so this is low risk.
      Rejecting U+2013 too only under-clears (the safe direction); other dash variants are a judgment call.
      A maintainer trusting the comment would treat hive ids as safe to interpolate; the comment asserts a property the validated code does not have.
      Whoever trusts the comment would believe the path is safe to pass to the shell, which is exactly how the command-injection hole in this function survives.
      Drop the rewrite and bind the city as given; the parameterization on line 45 already makes it safe.
      Correct the comment to the bounded per-depot size.
      If root is truly needed for the nginx master, it is worth a comment in the file saying so.
      Correct order is '(left - entered)'.
      """;

  /** Endings next to the closed list: each goes on to name something, or is not the whole code. */
  private static final String NEAR_MISSES =
      """
      The code is actually correct.
      The code is correct.
      The implementation is correct as written.
      The code is correct only if the caller holds the lock.
      The code is correct in the common case, but could benefit from a guard for the empty list.
      The code is correct but the logic is subtle and could benefit from a test.
      The code is correct but the logic is subtle and could benefit from a comment, and close() is never called.
      The code is correct but the logic is subtle and could benefit from a comment; the retry path is still broken.
      The code is correct but the logic is subtle and could benefit from a comment that says the lock is required.
      The code is correct but the logic is subtle and wrong for negative offsets.
      The code is correct, but could benefit from a corrected comment.
      The code is correct, but could benefit from a comment and a bounds check.
      The code is correct, but could benefit from a comment, except when start is negative.
      The code is not correct but could benefit from a comment.
      The code is almost correct but could benefit from a comment.
      The code is mostly correct, but could benefit from a comment.
      The code is correct today, but could benefit from a comment.
      The code is correct for ASCII but could benefit from a comment.
      The fix is correct, but the test never reaches it.
      The fix is correct but could benefit from a comment.
      The caller's code is correct but could benefit from a comment.
      The code of close() is correct but could benefit from a comment.
      The other code is correct but could benefit from a comment.
      The comment says the code is correct but could benefit from a comment.
      The author notes: the code is correct but could benefit from a comment.
      If every caller holds the lock, the code is correct but could benefit from a comment.
      Unless start is negative, the code is correct but could benefit from a comment.
      It is not obvious that the code is correct but could benefit from a comment.
      The channel is never closed, the code is correct but could benefit from a comment.
      The channel is never closed; the code is correct but could benefit from a comment.
      The offset is lost, i.e. the code is correct but could benefit from a comment.
      The query is correct but could benefit from an index.
      The code is correct but could benefit from a comment
      The code is correct but could benefit from a comment...
      The code is correct but could benefit from a comment?
      The code is correct but could benefit from a comment."
      The code is correct but could benefit from a comment. (Verify start first.)
      The code is correct but could benefit from a comment. See https://example.com/offsets
      **The code is correct** but could benefit from a comment.
      The code is correct but could benefit from a comm
      O código está correto, mas poderia se beneficiar de um comentário.
      """;

  static Stream<String> endingsThatStay() {
    return Stream.concat(POSTED_ENDINGS.lines(), NEAR_MISSES.lines());
  }

  @ParameterizedTest
  @MethodSource("endingsThatStay")
  void everyOtherEndingStays(String ending) {
    assertKept(described(ANALYSIS + ending));
    assertKept(described(ending));
  }

  @Test
  void theListOfEndingsThatStayIsNotCutShort() {
    assertTrue(endingsThatStay().distinct().count() >= 85);
  }

  @ParameterizedTest
  @ValueSource(strings = {"critical", "high", "CRITICAL", "High", "severe", ""})
  void aBlockingOrUnreadableRiskStays(String risk) {
    assertKept(finding(risk, "medium", FILE, 91, TITLE, ANALYSIS + ENDING));
  }

  @Test
  void aFindingWithNoRiskStays() {
    assertKept(finding(null, "medium", FILE, 91, TITLE, ANALYSIS + ENDING));
  }

  /** What stands before the ending names a second problem, or a comment that is wrong. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "The channel is also left open when read() throws. ",
        "Additionally, delete() swallows the exception. ",
        "Another problem is that size is read outside the lock. ",
        "A second issue: next is off by one. ",
        "The offset is wrong as well. ",
        "The comment above says the position is never 0, which misleads the reader. ",
        "The Javadoc promises an exception that read() never throws. ",
        "The documentation gives the wrong default. ",
        "The docstring names the wrong unit. ",
        "The README lists the old key. ",
        "The CHANGELOG entry says the opposite. ",
        "The PR description says start is never raised. ",
      })
  void aSecondProblemOrAWrongTextBesideItStays(String before) {
    assertKept(described(before + ENDING));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "read() may underflow and the channel leaks",
        "read() may underflow; delete() hides the failure",
        "read() may underflow, also in reopen()",
        "Comment on read() contradicts the code",
      })
  void aTitleThatNamesMoreThanTheRefutedCaseStays(String title) {
    assertKept(finding("low", "medium", FILE, 91, title, ANALYSIS + ENDING));
  }

  @Test
  void anUntitledFindingIsReadByItsDescription() {
    assertEquals(List.of(), kept(finding("low", "medium", FILE, 91, null, ANALYSIS + ENDING)));
  }

  /** Only a description of one paragraph is read: a break can end a list, a quote or code. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "- start may be negative\n- ",
        "The channel leaks.\n\n",
        "The channel leaks.\r",
        "```java\nchannel.position(start - dropped);\n```\n",
        "> The channel leaks.\n> ",
      })
  void anEndingAfterALineBreakStays(String before) {
    assertKept(described(before + ENDING));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "\n\n```java\n// start >= dropped here\n```",
        "\n\n- See `reopen()`.",
        "\n\n_Unverified: the second pass returned no verdict._",
        " [offsets](https://example.com)",
        "…",
      })
  void anythingAfterTheEndingStays(String after) {
    assertKept(described(ANALYSIS + ENDING + after));
  }

  @Test
  void anInjectionSinkTheFindingSaysNothingNeutralizesStays() {
    var sink =
        finding(
            "low",
            "medium",
            "src/query.py",
            4,
            "SQL injection in the ward filter",
            "The ward is concatenated into the SQL text and never escaped. " + ENDING);

    var left = kept(sink);

    assertEquals(1, left.size());
    assertEquals("high", left.getFirst().risk(), "the floor still lifts it");
  }

  @Test
  void theDropIsRememberedLikeTheSecondPassesRejection() {
    var session =
        ReviewSession.create(TestScopes.scope("owner/repo"), "owner/repo", 1021, "PR", "sha");
    var memory = new VerifierRejectionMemory();
    memory.remember(session, List.of(POSTED), kept(POSTED));

    var again = ReviewResponse.builder().findings(List.of(POSTED)).build();

    assertEquals(List.of(), memory.withoutRejectionsOnThisHead(session, again).findings());
  }

  @Test
  void aRealFindingMergedWithItsSelfRefutingCopyKeepsItsOwnText() {
    // The merge keeps the longest description. Were that the self-refuting one, the screen after
    // it would drop the real finding with it.
    var real =
        finding(
            "medium",
            "high",
            FILE,
            90,
            TITLE,
            "A negative start makes position() throw IllegalArgumentException.");

    for (var pair : List.of(List.of(real, POSTED), List.of(POSTED, real))) {
      var merged = new FindingDeduplicator().dedupe(responseOf(pair));

      assertEquals(1, merged.findings().size());
      assertEquals(real.description(), merged.findings().getFirst().description());
      assertEquals(merged.findings(), screened(merged).findings());
    }
  }

  @Test
  void copiesThatAllRefuteThemselvesMergeIntoOneThatIsDropped() {
    var shorter = finding("low", "medium", FILE, 90, TITLE, ENDING);

    var merged = new FindingDeduplicator().dedupe(responseOf(List.of(shorter, POSTED)));

    assertEquals(List.of(POSTED), merged.findings());
    assertEquals(List.of(), screened(merged).findings());
  }

  private static ReviewResponse responseOf(List<ReviewResponse.Finding> findings) {
    return ReviewResponse.builder().findings(findings).build();
  }

  @Test
  void aReviewWhoseOnlyFindingIsDroppedApprovesAsWithNoFinding() {
    var dropped = new FollowUpRounds(BlockingStrictness.BALANCED);
    var none = new FollowUpRounds(BlockingStrictness.BALANCED);

    var result = dropped.round(kept(POSTED));

    assertEquals(ReviewState.APPROVE, result.reviewState());
    assertEquals(none.round(List.of()).reviewState(), result.reviewState());
    assertEquals(0, dropped.threadsOn(FILE));
  }

  @Test
  void aSelfRefutingRepeatDoesNotCloseTheFindingAnEarlierRoundPosted() {
    var real =
        finding(
            "medium",
            "high",
            FILE,
            91,
            TITLE,
            "A negative start makes position() throw IllegalArgumentException.");
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    rounds.round(kept(real));

    var second = rounds.round(kept(POSTED));

    assertEquals(List.of(real.title()), rounds.open().stream().map(Finding::title).toList());
    assertEquals(1, rounds.openThreadsOf(real).size(), "its thread stays open");
    assertEquals(0, second.resolvedPreviousCount());
  }

  @Test
  void aSelfRefutingFindingAnEarlierRoundPostedStaysOpenWhenItIsRaisedAgain() {
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    rounds.round(List.of(POSTED));

    var second = rounds.round(kept(POSTED));

    assertEquals(List.of(POSTED.title()), rounds.open().stream().map(Finding::title).toList());
    assertEquals(0, second.resolvedPreviousCount());
  }

  @Test
  void aLongDescriptionIsReadInLinearTime() {
    var inputs =
        List.of(
            " ".repeat(400_000) + ENDING.substring(0, ENDING.length() - 1),
            "." + " ".repeat(400_000) + "x",
            ". ".repeat(200_000) + ENDING,
            "The code is correct but ".repeat(20_000),
            "So the ".repeat(60_000) + ENDING,
            "A. ".repeat(150_000) + ENDING,
            "x ".repeat(200_000) + "ends. " + ENDING,
            "not sql ".repeat(60_000) + "ends. " + ENDING);
    for (var input : inputs) {
      assertTimeoutPreemptively(Duration.ofSeconds(5), () -> kept(described(input)));
    }
  }

  @Test
  void aResponseWithNothingToDropIsHandedOnAsItIs() {
    var response = responseOf(List.of(described("position() throws for a negative start.")));

    assertSame(response, screened(response));
  }
}
