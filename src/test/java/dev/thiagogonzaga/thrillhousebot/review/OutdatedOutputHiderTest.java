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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.CommentVisibilityService;
import dev.thiagogonzaga.thrillhousebot.github.CommentVisibilityService.Entry;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.JsonNodeFactory;

class OutdatedOutputHiderTest {

  private static final String BOT = "thrillhousebot[bot]";
  private static final String ACME = "acme-reviewer[bot]";
  private static final BotIdentity IDENTITY = BotIdentity.of(BOT);
  private static final Instant START = Instant.parse("2026-01-02T00:00:00Z");

  private final ThrillhouseConfig config = mock(ThrillhouseConfig.class, RETURNS_DEEP_STUBS);
  private final CommentVisibilityService visibility = mock(CommentVisibilityService.class);
  private final OutdatedOutputHider hider =
      new OutdatedOutputHider(config, visibility, BotIdentity.of(BOT));
  private final List<Entry> comments = new ArrayList<>();
  private final List<Entry> reviews = new ArrayList<>();
  private final List<Finding> stillOpen = new ArrayList<>();

  @BeforeEach
  void on() {
    when(config.review().hideOutdated().enabled()).thenReturn(true);
    when(config.github().writeRetryBudget()).thenReturn(Duration.ZERO);
    when(visibility.comments("auth", "owner", "repo", 7)).thenReturn(comments);
    when(visibility.reviews("auth", "owner", "repo", 7)).thenReturn(reviews);
  }

  @Test
  void doesNothingWhenOff() {
    when(config.review().hideOutdated().enabled()).thenReturn(false);

    hide();

    verifyNoInteractions(visibility);
  }

  @Test
  void readsAMissingSettingAsOff() {
    var partial = mock(ThrillhouseConfig.class);
    var unset = new OutdatedOutputHider(partial, visibility, BotIdentity.of(BOT));

    unset.hide("auth", request(), START, List.of("ROOT1"), List.of());
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    when(partial.review()).thenReturn(review);
    unset.hide("auth", request(), START, List.of("ROOT1"), List.of());

    verifyNoInteractions(visibility);
  }

  /**
   * The openings and the pattern of the notices that name the bot are built once for each name, not
   * for each comment: once the hider has run, reading a thousand earlier comments compiles no more
   * patterns than reading one.
   */
  @ParameterizedTest
  @ValueSource(strings = {BOT, ACME})
  void readingAThousandCommentsCompilesNoMorePatternsThanReadingOne(String login) {
    var hiding = new OutdatedOutputHider(config, visibility, BotIdentity.of(login));
    comments.add(comment("C0", "Finding text 0.", login, 1));
    hiding.hide("auth", request(), START, List.of(), stillOpen);
    var one = compilesWhile(() -> hiding.hide("auth", request(), START, List.of(), stillOpen));
    for (var i = 1; i < 1000; i++) {
      comments.add(comment("C" + i, "Finding text " + i + ".", login, 1));
    }
    var thousand = compilesWhile(() -> hiding.hide("auth", request(), START, List.of(), stillOpen));

    assertEquals(one, thousand);
  }

  @Test
  void aCommentThatOnlyOpensLikeACoveredNoteIsNotOne() {
    assertFalse(OutdatedOutputHider.isNotice("A review of `main` shows a race.", IDENTITY));
  }

  @Test
  void keepsTheNewestSummaryAndTheNewestReview() {
    comments.add(comment("S1", PrSummaryGenerator.SUMMARY_MARKER + "\nold", BOT, 1));
    comments.add(comment("S2", PrSummaryGenerator.SUMMARY_MARKER + "\nnew", BOT, 1));
    reviews.add(review("R1", "first", "COMMENTED", 1));
    reviews.add(review("R2", "second", "COMMENTED", 3));
    reviews.add(review("REPLY", "", "COMMENTED", 3));

    assertEquals(List.of("S1", "R1"), hidden());
  }

  @Test
  void leavesAStandingRequestForChangesInView() {
    reviews.add(review("R1", "blocks", "CHANGES_REQUESTED", 1));
    reviews.add(review("R2", "later note", "COMMENTED", 3));

    assertEquals(List.of(), hidden());
  }

  @Test
  void hidesARequestForChangesALaterApprovalReplaced() {
    reviews.add(review("R1", "blocks", "CHANGES_REQUESTED", 1));
    reviews.add(review("R2", "", "APPROVED", 3));
    reviews.add(review("PENDING", "draft", "PENDING", 3));

    assertEquals(List.of("R1"), hidden());
  }

  @Test
  void hidesOnlyTheBotsOwnEarlierNotices() {
    var failure = "⚠️ **ThrillhouseBot review could not be completed.**\n\nretry";
    comments.add(comment("OLD", failure, BOT, 1));
    comments.add(comment("DURING", failure, BOT, 3));
    comments.add(comment("HUMAN", failure, "octocat", 1));
    comments.add(comment("ANSWER", "## 🤖 ThrillhouseBot commands", BOT, 1));
    comments.add(new Entry("DONE", failure, BOT, at(1), true, ""));

    assertEquals(List.of("OLD"), hidden());
  }

  /**
   * A custom App's notices open with its own name, and the ones posted before notices named it open
   * with the product's: the hider takes both for the bot's, and a notice naming another bot for
   * none.
   */
  @Test
  void hidesACustomLoginsNoticesUnderEitherName() {
    var acme = new OutdatedOutputHider(config, visibility, BotIdentity.of(ACME));
    var refused = " is posting the review as a regular comment instead.\n\nbody";
    comments.add(comment("NEW", "⏸️ Acme-reviewer is paused on this PR.", ACME, 1));
    comments.add(comment("OLD", "⏸️ ThrillhouseBot is paused on this PR.", ACME, 1));
    comments.add(
        comment("LEFT", "⚠️ 2 Acme-reviewer finding thread(s) could not be resolved.", ACME, 1));
    comments.add(comment("SUMMARY", "📋 An Acme-reviewer summary is already on this PR", ACME, 1));
    comments.add(comment("FAILED", "⚠️ **Acme-reviewer review could not be completed.**", ACME, 1));
    comments.add(comment("OTHER", "⏸️ Another-bot is paused on this PR.", ACME, 1));
    comments.add(
        comment("R1", "⚠️ GitHub refused the review post, so ThrillhouseBot" + refused, ACME, 1));
    comments.add(
        comment("R2", "⚠️ GitHub refused the review post, so Acme-reviewer" + refused, ACME, 2));
    comments.add(
        comment("R3", "⚠️ GitHub refused the review post, so Acme-reviewer" + refused, ACME, 3));

    assertEquals(List.of("NEW", "OLD", "LEFT", "SUMMARY", "FAILED", "R1", "R2"), hiddenBy(acme));
  }

  /**
   * A name with underscores goes into a notice with each one escaped, and the hider builds the
   * openings it looks for the same way, so the notice is still hidden.
   */
  @Test
  void hidesTheNoticesOfANameWithUnderscores() {
    var login = "_acme_[bot]";
    var underscores = new OutdatedOutputHider(config, visibility, BotIdentity.of(login));
    comments.add(comment("NEW", "⏸️ \\_acme\\_ is paused on this PR.", login, 1));
    comments.add(comment("OLD", "⏸️ ThrillhouseBot is paused on this PR.", login, 1));
    comments.add(comment("RAW", "⏸️ _acme_ is paused on this PR.", login, 1));

    assertEquals(List.of("NEW", "OLD"), hiddenBy(underscores));
  }

  @Test
  void hidesARefusedReviewBodyOnceSomethingNewerReplacesIt() {
    var note = ReviewPublisher.reviewRefusedNote(BrandChrome.proseName(IDENTITY)) + "\n\nbody";
    comments.add(comment("C1", note, BOT, 1));
    comments.add(comment("C2", ReadBackMarkers.REFUSED_REVIEW + "\n" + note, BOT, 2));
    comments.add(comment("C3", ReadBackMarkers.REFUSED_REVIEW + "\n" + note, BOT, 3));

    assertEquals(List.of("C1", "C2"), hidden());
  }

  @Test
  void keepsTheNewestBodyThatDescribesAStillOpenFindingInFull() {
    var open =
        new Finding(RiskLevel.HIGH, Confidence.HIGH, "A.java", 3, "Null check", "why", null, null);
    var listed = "- **HIGH" + ReviewPublisher.listingKey(open) + "3`)\n  why";
    stillOpen.add(open);
    reviews.add(review("OLDER", listed, "COMMENTED", 1));
    reviews.add(review("HOLDS", listed, "COMMENTED", 2));
    reviews.add(review("NAMES", "- `A.java:3` — Null check", "COMMENTED", 3));
    reviews.add(review("LAST", "latest", "COMMENTED", 4));

    assertEquals(List.of("OLDER", "NAMES"), hidden());
  }

  /** A body whose list folds each finding describes it in full as a flat bullet does (#1455). */
  @ParameterizedTest
  @ValueSource(strings = {"A.java", "a|b.java"})
  void keepsTheNewestBodyThatDescribesAStillOpenFindingInABlockOfItsOwn(String path) {
    var open =
        new Finding(RiskLevel.HIGH, Confidence.HIGH, path, 3, "Null | `check`", "why", null, null);
    var listed = "1 issue(s):\n\n" + NestedFindingDetails.renderFinding(open, "");
    stillOpen.add(open);
    reviews.add(review("OLDER", listed, "COMMENTED", 1));
    reviews.add(review("HOLDS", listed, "COMMENTED", 2));
    reviews.add(review("LAST", "latest", "COMMENTED", 3));

    assertEquals(List.of("OLDER"), hidden());
  }

  // A review body is read back with its runs of combining marks cut, and the finding's path is
  // held as written: the body that lists the finding is still found by its path.
  @Test
  void keepsTheBodyThatDescribesAFindingWhosePathIsCutWhenRead() {
    var path = "src/Cafe" + "\u0301".repeat(CombiningMarks.MAX_RUN + 10) + ".java";
    var open =
        new Finding(RiskLevel.HIGH, Confidence.HIGH, path, 3, "Null check", "why", null, null);
    var listed = "- **HIGH:** Null check (" + MarkdownSafe.codeSpan(path + ":3") + ")\n  why";
    stillOpen.add(open);
    reviews.add(review("OLDER", listed, "COMMENTED", 1));
    reviews.add(review("HOLDS", listed, "COMMENTED", 2));
    reviews.add(review("LAST", "latest", "COMMENTED", 3));

    assertEquals(List.of("OLDER"), hidden());
  }

  // A path holding a pipe was written between backticks before it was a code element: a body
  // posted then still describes the finding, and stays while nothing newer does.
  @Test
  void keepsABodyThatNamesAPathHoldingAPipeAsItWasWrittenBefore() {
    var open =
        new Finding(
            RiskLevel.HIGH, Confidence.HIGH, "a|b.java", 3, "Null check", "why", null, null);
    stillOpen.add(open);
    reviews.add(review("BEFORE", "- **HIGH:** Null check (`a|b.java:3`)\n  why", "COMMENTED", 1));
    reviews.add(review("LAST", "latest", "COMMENTED", 2));

    assertEquals(List.of(), hidden());
  }

  @Test
  void recognizesTheAnswerForThreadsLeftOpenWhateverTheCount() {
    assertTrue(
        OutdatedOutputHider.isNotice(
            "⚠️ 12 ThrillhouseBot finding thread(s) could not be resolved and stay(s) open.",
            IDENTITY));
    assertFalse(
        OutdatedOutputHider.isNotice("⚠️ 12 callers still use the old signature.", IDENTITY));
  }

  @Test
  void hidesTheRootOfAThreadGitHubWouldNotResolve() {
    hider.hide("auth", request(), START, List.of("ROOT1"), List.of());

    verify(visibility).minimize("auth", "ROOT1");
  }

  @ParameterizedTest
  @ValueSource(strings = {"Resource not accessible by integration", "Could not resolve to a node"})
  void aRefusalStopsThePassOnlyWhenTheAppMayNotMinimize(String message) {
    var errors = JsonNodeFactory.instance.arrayNode();
    errors.addObject().put("message", message);
    doThrow(GitHubGraphQLException.from(errors))
        .when(visibility)
        .minimize(anyString(), anyString());

    assertDoesNotThrow(() -> hider.hide("auth", request(), START, List.of("A", "B"), List.of()));

    var attempts = message.startsWith("Resource") ? 1 : 2;
    verify(visibility, times(attempts)).minimize(anyString(), any());
  }

  @Test
  void recognizesTheReviewPathsNotices() {
    var identity = BotIdentity.of(BOT);
    for (var notice :
        List.of(
            RunningReviewCoverage.coveredNotice("abcdef1234"),
            RunningReviewCoverage.postedNotice("abcdef1234"),
            RunningReviewCoverage.summaryNotRunNotice("abcdef1234"),
            MaintainerReplyService.CLEAR_DIRECTIVE_ACK,
            MaintainerReplyService.DECLINE_DIRECTIVE_ACK,
            MaintainerReplyService.CLEAR_DIRECTIVE_AMBIGUOUS_RANGE_ACK,
            MaintainerReplyService.DECLINE_DIRECTIVE_AMBIGUOUS_RANGE_ACK,
            MaintainerReplyService.clearDirectiveNoLocatorAck(identity),
            MaintainerReplyService.declineDirectiveNoLocatorAck(identity),
            MaintainerReplyService.clearDirectiveUnauthorizedAck(identity),
            MaintainerReplyService.declineDirectiveUnauthorizedAck(identity),
            MaintainerReplyService.MIXED_DIRECTIVE_ACK,
            MaintainerReplyService.MIXED_DIRECTIVE_AMBIGUOUS_RANGE_ACK,
            MaintainerReplyService.mixedDirectiveNoLocatorAck(identity),
            MaintainerReplyService.mixedDirectiveUnauthorizedAck(identity),
            DirectiveFeedback.unreadDirectiveAck(identity))) {
      assertTrue(OutdatedOutputHider.isNotice(notice, identity), notice);
    }
  }

  @Test
  void recognizesAndMinimizesMixedDirectiveFeedbackAcknowledgements() {
    var rows =
        List.of(
            new FindingLedger.Row(
                "r",
                new FindingLedger.Subject("src/R.java", 10, "medium", "high", "Resolved one", null),
                null,
                null,
                new FindingLedger.Status(FindingLedger.OPEN, null, null, null),
                null),
            new FindingLedger.Row(
                "d",
                new FindingLedger.Subject("src/D.java", 20, "medium", "high", "Declined one", null),
                null,
                null,
                new FindingLedger.Status(FindingLedger.OPEN, null, null, null),
                null));
    var bothMatched =
        DirectiveFeedback.ack(
                """
                @thrillhousebot resolved `src/R.java:10` — Resolved one
                @thrillhousebot declined `src/D.java:20` — Declined one
                By design.""",
                IDENTITY,
                rows)
            .orElseThrow();
    var resolvedOnlyMatched =
        DirectiveFeedback.ack(
                """
                @thrillhousebot resolved `src/R.java:10` — Resolved one
                @thrillhousebot declined `src/X.java:99` — Unknown""",
                IDENTITY,
                rows)
            .orElseThrow();
    var declinedOnlyMatched =
        DirectiveFeedback.ack(
                """
                @thrillhousebot resolved `src/X.java:99` — Unknown
                @thrillhousebot declined `src/D.java:20` — Declined one
                By design.""",
                IDENTITY,
                rows)
            .orElseThrow();
    var noneMatched =
        DirectiveFeedback.ack(
                """
                @thrillhousebot resolved `src/X.java:99` — Unknown
                @thrillhousebot declined `src/Y.java:99` — Unknown""",
                IDENTITY,
                rows)
            .orElseThrow();

    comments.add(comment("M_BOTH", bothMatched, BOT, 1));
    comments.add(comment("M_RES", resolvedOnlyMatched, BOT, 1));
    comments.add(comment("M_DEC", declinedOnlyMatched, BOT, 1));
    comments.add(comment("M_NONE", noneMatched, BOT, 1));

    for (var entry : comments) {
      assertTrue(OutdatedOutputHider.isNotice(entry.body(), IDENTITY), entry.id());
    }
    assertEquals(List.of("M_BOTH", "M_RES", "M_DEC", "M_NONE"), hidden());
  }

  @Test
  void recognizesAndMinimizesDirectiveFeedbackAcknowledgementsWithNonOpenFindings() {
    var open =
        new FindingLedger.Row(
            "open",
            new FindingLedger.Subject("src/Open.java", 10, "medium", "high", "Open issue", null),
            null,
            null,
            new FindingLedger.Status(FindingLedger.OPEN, null, null, null),
            null);
    var closed =
        new FindingLedger.Row(
            "closed",
            new FindingLedger.Subject(
                "src/Closed.java", 20, "medium", "high", "Closed issue", null),
            null,
            null,
            new FindingLedger.Status(FindingLedger.RESOLVED, null, null, null),
            null);
    var closedTwo =
        new FindingLedger.Row(
            "closed2",
            new FindingLedger.Subject("src/Closed2.java", 30, "medium", "high", "Closed two", null),
            null,
            null,
            new FindingLedger.Status(FindingLedger.JUSTIFIED, null, null, null),
            null);
    var mixedMatched =
        DirectiveFeedback.ack(
                """
                @thrillhousebot resolved `src/Open.java:10` — Open issue
                @thrillhousebot declined `src/Closed.java:20` — Closed issue
                By design.""",
                IDENTITY,
                List.of(open, closed))
            .orElseThrow();
    var mixedOnlyClosedMatched =
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/Closed.java:20` — Closed issue",
                IDENTITY,
                List.of(open, closed))
            .orElseThrow();
    var closedResolvedOnly =
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/Closed.java:20` — Closed issue",
                IDENTITY,
                List.of(closed))
            .orElseThrow();
    var closedDeclinedOnly =
        DirectiveFeedback.ack(
                "@thrillhousebot declined `src/Closed.java:20` — Closed issue\nBy design.",
                IDENTITY,
                List.of(closed))
            .orElseThrow();
    var closedMixed =
        DirectiveFeedback.ack(
                """
                @thrillhousebot resolved `src/Closed.java:20` — Closed issue
                @thrillhousebot declined `src/Closed2.java:30` — Closed two
                By design.""",
                IDENTITY,
                List.of(closed, closedTwo))
            .orElseThrow();

    comments.add(comment("MIXED_MATCH", mixedMatched, BOT, 1));
    comments.add(comment("MIXED_CLOSED", mixedOnlyClosedMatched, BOT, 1));
    comments.add(comment("CLOSED_RES", closedResolvedOnly, BOT, 1));
    comments.add(comment("CLOSED_DEC", closedDeclinedOnly, BOT, 1));
    comments.add(comment("CLOSED_MIXED", closedMixed, BOT, 1));

    for (var entry : comments) {
      assertTrue(OutdatedOutputHider.isNotice(entry.body(), IDENTITY), entry.id());
    }
    assertEquals(
        List.of("MIXED_MATCH", "MIXED_CLOSED", "CLOSED_RES", "CLOSED_DEC", "CLOSED_MIXED"),
        hidden());
  }

  private void hide() {
    hider.hide("auth", request(), START, List.of(), stillOpen);
  }

  private List<String> hidden() {
    return hiddenBy(hider);
  }

  private List<String> hiddenBy(OutdatedOutputHider hiding) {
    var ids = new ArrayList<String>();
    doAnswer(
            call -> {
              ids.add(call.getArgument(1));
              return null;
            })
        .when(visibility)
        .minimize(anyString(), anyString());
    hiding.hide("auth", request(), START, List.of(), stillOpen);
    return ids;
  }

  private static ReviewOrchestrator.ReviewRequest request() {
    return ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 7)
        .commitSha("abcdefgh")
        .prTitle("Test PR")
        .prDescription("")
        .baseSha("base1234567")
        .defaultBranch("main")
        .installationId(123L)
        .repositoryId(1L)
        .baseRef("main")
        .build();
  }

  /** How many patterns {@code action} compiles. */
  private static int compilesWhile(Runnable action) {
    var compiles = new AtomicInteger();
    try (var _ =
        mockStatic(
            Pattern.class,
            call -> {
              if ("compile".equals(call.getMethod().getName())) {
                compiles.incrementAndGet();
              }
              return call.callRealMethod();
            })) {
      action.run();
    }
    return compiles.get();
  }

  private static Instant at(int day) {
    return Instant.parse("2026-01-0" + day + "T00:00:00Z");
  }

  private static Entry comment(String id, String body, String login, int day) {
    return new Entry(id, body, login, at(day), false, "");
  }

  private static Entry review(String id, String body, String state, int day) {
    return new Entry(id, body, BOT, at(day), false, state);
  }
}
