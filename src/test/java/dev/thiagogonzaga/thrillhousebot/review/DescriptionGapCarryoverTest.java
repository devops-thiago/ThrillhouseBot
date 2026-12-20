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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient.IssueComment;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.review.ai.PrReviewPrompts;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Carrying the Description vs. Implementation gaps across rounds (#923). */
class DescriptionGapCarryoverTest {

  private static final BotIdentity BOT = BotIdentity.of("thrillhousebot[bot]");

  private static final String LINKED_113 =
      """
      Issues this pull request is linked to: #113

      ### Issue #113: Resale marketplace
      Linked by: a closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] at most 8 open listings per seller per event, with a clear rejection
      - [ ] expire listings past a configurable TTL
      """;

  private static final String LINKED_TWO =
      """
      Issues this pull request is linked to: #120, #122

      ### Issue #120: Upload limits
      Linked by: a closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] reject request bodies over the limit with 413
      ### Issue #122: Archive size
      Linked by: a closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] refuse archives larger than 64 MiB when unpacking
      """;

  private static final String CAP_GAP =
      "Linked issue #113: at most 8 open listings per seller per event with a clear rejection"
          + " — no file in the changed-file list implements or tests this cap.";

  private static IssueComment comment(String login, String body) {
    return IssueComments.of(body, new GitHubReviewClient.ReviewResponse.User(login));
  }

  private static IssueComment summaryComment(String body) {
    return comment("thrillhousebot[bot]", PrSummaryGenerator.SUMMARY_MARKER + "\n" + body);
  }

  private static ReviewResponse.Summary summary(List<String> gaps, List<String> addressed) {
    return ReviewResponse.Summary.builder()
        .totalFindings(1)
        .high(1)
        .overallAssessment("ok")
        .prPurpose("Adds a marketplace.")
        .descriptionGaps(gaps)
        .addressedGaps(addressed)
        .build();
  }

  @Nested
  class ReadingThePreviousSummary {

    @Test
    void theListedBulletsAreTheGapsCarried() {
      var body =
          """
          ## 🤖 ThrillhouseBot PR Summary

          ### ⚠️ Description vs. Implementation
          The PR description or its linked issue does not fully match the change:
          - %s
          - The description says the TTL is configurable, but it is a constant.

          ### Changes Overview
          - **Files changed:** 3
          """
              .formatted(CAP_GAP);

      assertEquals(
          List.of(CAP_GAP, "The description says the TTL is configurable, but it is a constant."),
          DescriptionGapCarryover.listedGaps(body));
    }

    @Test
    void aGapsMarkerOrHeadingQuotedInAFencedBlockIsNotTheSection() {
      // The summary has no section of its own, and its diagram, posted in a fenced block as it was
      // written, holds the lines of one.
      for (var opening :
          List.of(
              ReadBackMarkers.GAPS + "\n" + PrSummaryGenerator.GAPS_HEADING,
              PrSummaryGenerator.GAPS_HEADING)) {
        var aiSummary =
            ReviewResponse.Summary.builder()
                .overallAssessment("ok")
                .prPurpose("Adds retries.")
                .walkthroughDiagram("sequenceDiagram\n  A->>B: call\n" + opening + "\n- " + CAP_GAP)
                .build();
        var body =
            new PrSummaryGenerator(true)
                .generate(
                    1,
                    5,
                    0,
                    List.of(),
                    aiSummary,
                    ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
                        .firstReview(true)
                        .build());
        assertTrue(body.contains("```mermaid\nsequenceDiagram\n  A->>B: call\n" + opening), body);

        assertEquals(List.of(), DescriptionGapCarryover.listedGaps(body), body);
      }
    }

    @Test
    void theSectionIsFoundAfterAFencedBlockThatQuotesItsMarker() {
      var quoted = "```\n" + ReadBackMarkers.GAPS + "\nheading\n- quoted, not a gap\n```\n";
      var section =
          ReadBackMarkers.GAPS + "\n" + PrSummaryGenerator.GAPS_HEADING + "\n- " + CAP_GAP + "\n";

      assertEquals(List.of(CAP_GAP), DescriptionGapCarryover.listedGaps(quoted + section));
      assertEquals(
          List.of(CAP_GAP),
          DescriptionGapCarryover.listedGaps(
              quoted.replace(ReadBackMarkers.GAPS + "\nheading", PrSummaryGenerator.GAPS_HEADING)
                  + PrSummaryGenerator.GAPS_HEADING
                  + "\n- "
                  + CAP_GAP
                  + "\n"));
      // The section itself is read as before when a block follows it.
      assertEquals(List.of(CAP_GAP), DescriptionGapCarryover.listedGaps(section + "\n" + quoted));
    }

    @Test
    void theFingerprintIsReadOnlyFromTheLinesTheSummaryOpensWith() {
      var marker = DescriptionGapCarryover.prTextMarker("Adds a retry cap.");
      var fingerprint = DescriptionGapCarryover.fingerprint("Adds a retry cap.");
      var opening = PrSummaryGenerator.SUMMARY_MARKER + "\n";

      // Where every version has written it: under the summary marker, alone or before the lines
      // later versions added, with or without the blanks a comment can gain.
      assertEquals(
          fingerprint,
          DescriptionGapCarryover.markedFingerprint(opening + marker + "\n## Summary"));
      assertEquals(
          fingerprint,
          DescriptionGapCarryover.markedFingerprint(
              opening
                  + AgentNextSteps.headMarker("abc1234")
                  + "\r\n  "
                  + marker
                  + "  \r\n<!-- thrillhousebot:findings v=1 [] -->\n## Summary"));
      // A summary without the line quotes one further down, in a block of code or after text.
      assertNull(
          DescriptionGapCarryover.markedFingerprint(
              opening + "## Summary\n```\n" + marker + "\n```\n"));
      assertNull(DescriptionGapCarryover.markedFingerprint(opening + "\n" + marker));
      assertNull(DescriptionGapCarryover.markedFingerprint("x\n" + marker + "\ny"));
    }

    @Test
    void aSummaryThatEchoedALabelIsReadBackWithoutIt() {
      // #970: rounds 3 of ThrillhouseBot-test#185 and #186 posted "- G1: <gap>" and a bare "- G1"
      // bullet; the next round must carry the gap itself, not the label, nor an empty gap.
      var body =
          PrSummaryGenerator.GAPS_HEADING
              + "\nThe PR description or its linked issue does not fully match the change:\n"
              + "- G1\n- G1: "
              + CAP_GAP
              + "\n- Gateway retries are described as bounded, but the loop has no limit.\n";

      assertEquals(
          List.of(CAP_GAP, "Gateway retries are described as bounded, but the loop has no limit."),
          DescriptionGapCarryover.listedGaps(body));
    }

    @Test
    void aSectionThatCollapsedOntoFindingsCarriesNothing() {
      // The line a summary posted before #964 rendered when every gap collapsed onto a finding.
      var body =
          PrSummaryGenerator.GAPS_HEADING
              + "\nEvery mismatch found between the description and the change is reported as a"
              + " finding below, so it is not repeated here."
              + "\n\n### Changes Overview\n- **Files changed:** 3\n";

      assertEquals(List.of(), DescriptionGapCarryover.listedGaps(body));
      assertEquals(List.of(), DescriptionGapCarryover.listedGaps("## Summary\nno section\n"));
    }

    @Test
    void aBulletNamingAFindingIsNotCarriedAsAGap() {
      // #964: the finding is carried as a finding, and keeps its own bullet while it is open.
      var body =
          PrSummaryGenerator.GAPS_HEADING
              + "\nThe PR description does not fully match the change:\n- "
              + PrSummaryGenerator.GAP_FINDING_PREFIX
              + "Description claims five-minute caching; no cache exists (`go/handler.go:35`)\n"
              + "  continued text of that bullet\n- "
              + CAP_GAP
              + "\n\n### Changes Overview\n";

      assertEquals(List.of(CAP_GAP), DescriptionGapCarryover.listedGaps(body));
    }

    @Test
    void aBulletQuotingAMarkerInCodeIsStillAGap() {
      var finding = "The docs say `" + ReadBackMarkers.GAP_FINDING + "` is never written";
      var criterion = "`" + ReadBackMarkers.GAP_CRITERION_FINDING + "` is not documented";
      var body =
          PrSummaryGenerator.GAPS_HEADING
              + "\nintro:\n- "
              + finding
              + "\n- "
              + criterion
              + "\n\n### Changes Overview\n";

      assertEquals(List.of(finding, criterion), DescriptionGapCarryover.listedGaps(body));
    }

    @Test
    void aBulletEndingInASingleMarkerNamesNoFinding() {
      var body =
          PrSummaryGenerator.SUMMARY_MARKER
              + "\n"
              + PrSummaryGenerator.GAPS_HEADING
              + "\nintro:\n- The docs never mention "
              + ReadBackMarkers.GAP_FINDING
              + "\n\n### Changes Overview\n";

      var conversation = List.of(comment("thrillhousebot[bot]", body));

      assertEquals(
          java.util.Set.of(), DescriptionGapCarryover.previousFindingReferences(conversation, BOT));
    }

    @Test
    void aGapWrappedOntoASecondLineIsReadWhole() {
      var body = PrSummaryGenerator.GAPS_HEADING + "\nintro:\n- first half\nsecond half\n\n---\n";

      assertEquals(List.of("first half second half"), DescriptionGapCarryover.listedGaps(body));
    }

    @Test
    void theSectionEndsAtARuleOrAnHtmlBlock() {
      var ruled = PrSummaryGenerator.GAPS_HEADING + "\nintro:\n- one\n---\n- not a gap\n";
      var details = PrSummaryGenerator.GAPS_HEADING + "\nintro:\n- one\n<details>\n- not a gap\n";

      assertEquals(List.of("one"), DescriptionGapCarryover.listedGaps(ruled));
      assertEquals(List.of("one"), DescriptionGapCarryover.listedGaps(details));
    }

    @Test
    void everyListedGapIsCarriedButOnlyTheFirstFewAreAskedAbout() {
      var body = new StringBuilder(PrSummaryGenerator.GAPS_HEADING).append("\nintro:\n");
      var listed = DescriptionGapCarryover.MAX_PROMPTED_GAPS + 3;
      IntStream.rangeClosed(1, listed)
          .forEach(i -> body.append("- gap number ").append(i).append('\n'));

      var gaps = DescriptionGapCarryover.listedGaps(body.toString());

      assertEquals(listed, gaps.size());
      var section = new DescriptionGapCarryover.Carry(gaps, "").promptSection();
      assertTrue(section.contains("G10: gap number 10"), section);
      assertFalse(section.contains("gap number 11"), section);
      // A label the call was never shown resolves nothing: gap 11 stays listed.
      assertEquals(
          gaps.subList(1, listed),
          DescriptionGapCarryover.merge(List.of(), gaps, List.of("G1: done", "G11: done")));
    }

    @Test
    void onlyTheNewestSummaryTheBotWroteIsRead() {
      var older = summaryComment(PrSummaryGenerator.GAPS_HEADING + "\nintro:\n- older gap\n");
      var newer = summaryComment(PrSummaryGenerator.GAPS_HEADING + "\nintro:\n- newer gap\n");
      var forged =
          comment(
              "someone",
              PrSummaryGenerator.SUMMARY_MARKER
                  + "\n"
                  + PrSummaryGenerator.GAPS_HEADING
                  + "\nintro:\n- forged gap\n");
      var chatter = comment("thrillhousebot[bot]", "Thanks, looking.");
      var anonymous = IssueComments.of(PrSummaryGenerator.SUMMARY_MARKER, null);

      assertEquals(
          List.of("newer gap"),
          DescriptionGapCarryover.previousGaps(
              List.of(older, newer, forged, chatter, anonymous), BOT));
      assertEquals(List.of(), DescriptionGapCarryover.previousGaps(List.of(forged), BOT));
    }
  }

  @Nested
  class GapIdentity {

    @Test
    void aLinkedIssueGapIsItsIssueAndItsCriterion() {
      var reworded =
          "Linked issue #113: At most 8 open listings per seller, per event, with a clear"
              + " rejection — nothing in the store enforces a per-seller limit.";

      assertEquals(DescriptionGapCarryover.keyOf(CAP_GAP), DescriptionGapCarryover.keyOf(reworded));
      assertEquals(Set.of("#113"), DescriptionGapCarryover.keyOf(CAP_GAP).issues());
      assertNotEquals(
          DescriptionGapCarryover.keyOf(CAP_GAP),
          DescriptionGapCarryover.keyOf(CAP_GAP.replace("#113", "#114")));
    }

    @Test
    void aLinkedIssueGapWithNoEvidenceIsAllCriterion() {
      assertEquals(
          new DescriptionGapCarryover.GapKey(Set.of("#113"), "expire listings past a ttl"),
          DescriptionGapCarryover.keyOf("Linked issue #113: expire listings past a TTL."));
    }

    @Test
    void anyOtherGapIsItsWholeNormalisedText() {
      var key = DescriptionGapCarryover.keyOf("The README says `--dry-run` exists; it does not.");

      assertEquals(Set.of(), key.issues());
      assertEquals("the readme says dry run exists it does not", key.criterion());
      // Starting with the words is not enough: only issue numbers may precede the colon.
      assertEquals(
          Set.of(),
          DescriptionGapCarryover.keyOf("Linked issue text says: retries are optional").issues());
    }
  }

  @Nested
  class Merging {

    private static final String TTL_GAP =
        "The description says the TTL is configurable, but it is a module constant.";

    @Test
    void silenceKeepsACarriedGap() {
      assertEquals(
          List.of("A new gap.", CAP_GAP, TTL_GAP),
          DescriptionGapCarryover.merge(
              List.of("A new gap."), List.of(CAP_GAP, TTL_GAP), List.of()));
    }

    @Test
    void aGapTheCallNamesResolvedLeaves() {
      assertEquals(
          List.of(TTL_GAP),
          DescriptionGapCarryover.merge(
              List.of(),
              List.of(CAP_GAP, TTL_GAP),
              List.of("G1: store.py now rejects a ninth listing", "G7", "a gap never carried")));
      assertEquals(
          List.of(CAP_GAP),
          DescriptionGapCarryover.merge(List.of(), List.of(CAP_GAP, TTL_GAP), List.of(TTL_GAP)));
      assertEquals(
          List.of(CAP_GAP, TTL_GAP),
          DescriptionGapCarryover.merge(List.of(), List.of(CAP_GAP, TTL_GAP), List.of("G0")));
    }

    @Test
    void aGapReportedAgainKeepsItsFreshWordingOnce() {
      var fresh =
          "Linked issue #113: at most 8 open listings per seller per event, with a clear"
              + " rejection — still no per-seller limit anywhere in the change.";

      assertEquals(
          List.of(fresh, TTL_GAP),
          DescriptionGapCarryover.merge(List.of(fresh), List.of(CAP_GAP, TTL_GAP), List.of()));
    }

    @Test
    void aLinkedIssueGapLeavesWithItsIssueButStaysWhenNothingWasRead() {
      var gaps = List.of(CAP_GAP, TTL_GAP);

      assertEquals(List.of(TTL_GAP), DescriptionGapCarryover.stillLinked(gaps, read("#200")));
      assertEquals(gaps, DescriptionGapCarryover.stillLinked(gaps, read("#113")));
      assertEquals(gaps, DescriptionGapCarryover.stillLinked(gaps, read()));
    }

    @Test
    void aLinkedIssueGapStaysWhileItsIssueIsLinkedButUnreadOrTheLinkedSetIsNotKnown() {
      var gaps = List.of(CAP_GAP, TTL_GAP);
      var section = "Issues this pull request is linked to: #200\n";

      assertEquals(
          gaps,
          DescriptionGapCarryover.stillLinked(
              gaps, new TicketContextResolver.LinkedIssues(section, complete("#200", "#113"))));
      assertEquals(
          gaps,
          DescriptionGapCarryover.stillLinked(
              gaps, new TicketContextResolver.LinkedIssues(section, null)));
      assertEquals(
          gaps,
          DescriptionGapCarryover.stillLinked(
              gaps,
              new TicketContextResolver.LinkedIssues(
                  section, new IssueTrackerProvider.LinkedSet(List.of("#200"), false))));
      assertEquals(
          List.of(TTL_GAP),
          DescriptionGapCarryover.stillLinked(
              gaps, new TicketContextResolver.LinkedIssues(section, complete("#200"))));
    }

    /** A linked set holding every issue the pull request links. */
    private static IssueTrackerProvider.LinkedSet complete(String... keys) {
      return new IssueTrackerProvider.LinkedSet(List.of(keys), true);
    }

    /** A round that read exactly the issues {@code keys}, every one the pull request links. */
    private static TicketContextResolver.LinkedIssues read(String... keys) {
      return TicketContextResolver.LinkedIssues.allRead(
          keys.length == 0
              ? ""
              : "Issues this pull request is linked to: " + String.join(", ", keys) + "\n");
    }
  }

  /**
   * A carried {@code Linked issue #N:} gap whose issue is still linked but could not be read this
   * round stays; it leaves only once the pull request no longer links the issue (#1846).
   */
  @Nested
  class AnIssueLinkedButNotRead {

    /** The section of a round that read #120 alone, of the #120 and #122 the pull request links. */
    private static final String READ_120 =
        """
        Issues this pull request is linked to: #120

        ### Issue #120: Upload limits
        Linked by: a closing keyword in the PR body
        Acceptance criteria (from the issue):
        - [ ] reject request bodies over the limit with 413
        """;

    private static final String PR_TEXT =
        "Title: feat: upload limits\nDescription:\nRejects oversized uploads and archives.\n";

    private static final String GAP_122 =
        "Linked issue #122: refuse archives larger than 64 MiB when unpacking — no changed file"
            + " checks the archive size.";

    private static final String QUOTED_122 =
        "Linked issue #122: \"refuse archives larger than 64 MiB when unpacking\" — the unpacker"
            + " reads every entry whatever its size.";

    private static final String GAP_BOTH =
        "Linked issue #120 or #122: refuse archives larger than 64 MiB when unpacking — nothing"
            + " in the change reads the archive size.";

    private static final String DESCRIPTION_GAP =
        "The description says uploads are streamed, but the handler buffers the whole body.";

    private static List<IssueComment> listing(String... gaps) {
      var body = new StringBuilder(PrSummaryGenerator.GAPS_HEADING).append("\nIntro:\n");
      for (var gap : gaps) {
        body.append("- ").append(gap).append('\n');
      }
      return List.of(summaryComment(body.append("\n### Changes Overview\n").toString()));
    }

    /** The carry where the pull request links all of {@code linked}; none known for null. */
    private static DescriptionGapCarryover.Carry carry(List<String> linked, String... gaps) {
      return carry(linked == null ? null : new IssueTrackerProvider.LinkedSet(linked, true), gaps);
    }

    private static DescriptionGapCarryover.Carry carry(
        IssueTrackerProvider.LinkedSet linked, String... gaps) {
      return DescriptionGapCarryover.of(
          listing(gaps),
          BOT,
          new TicketContextResolver.LinkedIssues(READ_120, linked),
          PR_TEXT,
          false,
          List.of());
    }

    @Test
    void aGapOnALinkedIssueThatCouldNotBeReadStays() {
      var carry = carry(List.of("#120", "#122"), GAP_122, QUOTED_122, DESCRIPTION_GAP);

      assertEquals(List.of(GAP_122, QUOTED_122, DESCRIPTION_GAP), carry.gaps());
      assertEquals(
          List.of(GAP_122, QUOTED_122, DESCRIPTION_GAP),
          carry.apply(summary(List.of(), List.of())).descriptionGaps());
      assertEquals(
          List.of(GAP_122, QUOTED_122, DESCRIPTION_GAP), carry.apply(null).descriptionGaps());
    }

    @Test
    void aGapNamingAReadIssueAndAnUnreadOneStays() {
      var carry = carry(List.of("#120", "#122"), GAP_BOTH);

      assertEquals(List.of(GAP_BOTH), carry.gaps());
      assertEquals(List.of(GAP_BOTH), carry.apply(summary(List.of(), List.of())).descriptionGaps());
    }

    @Test
    void aGapOnAnIssueNoLongerLinkedLeaves() {
      var carry = carry(List.of("#120"), GAP_122, GAP_BOTH, DESCRIPTION_GAP);

      assertEquals(List.of(GAP_BOTH, DESCRIPTION_GAP), carry.gaps());
      assertEquals(
          List.of(DESCRIPTION_GAP), carry.apply(summary(List.of(), List.of())).descriptionGaps());
    }

    /**
     * With the linked set not known no gap leaves as unlinked, but no issue is known to be linked
     * and unread either, so the gap is held to the issue text the round read.
     */
    @Test
    void withTheLinkedSetNotKnownTheGapIsCarriedAndHeldToTheIssuesRead() {
      var carry = carry((IssueTrackerProvider.LinkedSet) null, GAP_122, DESCRIPTION_GAP);

      assertEquals(List.of(GAP_122, DESCRIPTION_GAP), carry.gaps());
      assertEquals(
          List.of(DESCRIPTION_GAP), carry.apply(summary(List.of(), List.of())).descriptionGaps());
    }

    /** L1-V1-1846-01: an unread issue's gap still answers for what it says of the PR text. */
    @Test
    void anUnreadIssuesGapThatMisquotesThePrTextIsDropped() {
      var misquote =
          "Linked issue #122: refuse archives larger than 64 MiB when unpacking — the PR"
              + " description claims 'every archive over 64 MiB is refused', but nothing checks"
              + " the size.";
      var carry = carry(List.of("#120", "#122"), GAP_122, misquote);

      assertEquals(List.of(GAP_122, misquote), carry.gaps());
      assertEquals(List.of(GAP_122), carry.apply(summary(List.of(), List.of())).descriptionGaps());
    }

    /**
     * L1-V1-1846-01: with the ticket context off no issue is linked as far as the round knows, so a
     * bullet misquoting the PR text is dropped as it was before #1846.
     */
    @Test
    void withTicketContextOffAMisquotingLinkedIssueBulletIsDropped() {
      var prText =
          "Title: feat(rust): add the bookings service\nDescription:\nAdds the bookings"
              + " service.\n\nThe README moves to `docs/RUST-V10.md` unchanged.\n";
      var probe =
          "Linked issue #12: keep the README path stable — PR description claims '[t]he README"
              + " moves to docs/RUST-VEV10.md unchanged' but the rename is to docs/RUST-V10.md";
      var carry =
          DescriptionGapCarryover.of(
              List.of(), BOT, TicketContextResolver.LinkedIssues.NONE, prText, false, List.of());

      assertEquals(List.of(), carry.apply(summary(List.of(probe), List.of())).descriptionGaps());
    }

    /**
     * A set that is not complete keeps every gap in the carry; only an issue among the links found
     * is known to be linked and unread, so only its gap skips the issue text.
     */
    @Test
    void aSetThatIsNotCompleteKeepsTheGapAndSkipsTheIssueTextOnlyForALinkFound() {
      var found =
          carry(new IssueTrackerProvider.LinkedSet(List.of("#120", "#122"), false), GAP_122);
      var notFound = carry(new IssueTrackerProvider.LinkedSet(List.of("#120"), false), GAP_122);

      assertEquals(List.of(GAP_122), found.gaps());
      assertEquals(List.of(GAP_122), found.apply(summary(List.of(), List.of())).descriptionGaps());
      assertEquals(List.of(GAP_122), notFound.gaps());
      assertEquals(List.of(), notFound.apply(summary(List.of(), List.of())).descriptionGaps());
    }

    /** The next round reads the gap back from the rendered summary, with #122 still unread. */
    @Test
    void theUnreadIssuesGapIsRenderedAndReadBackNextRound() {
      var round1 =
          new PrSummaryGenerator(false)
              .generate(
                  1,
                  1,
                  0,
                  List.of(),
                  new CiFailureOverview.Overview(
                      carry(List.of("#120", "#122"), GAP_122).apply(summary(List.of(), List.of())),
                      ""),
                  ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
                      .build(),
                  PrSummaryGenerator.DescriptionSources.builder().linkedIssues(READ_120).build());

      assertEquals(List.of(GAP_122), DescriptionGapCarryover.listedGaps(round1));
      var round2 =
          DescriptionGapCarryover.of(
              List.of(summaryComment(round1)),
              BOT,
              new TicketContextResolver.LinkedIssues(
                  READ_120, new IssueTrackerProvider.LinkedSet(List.of("#120", "#122"), true)),
              PR_TEXT,
              false,
              List.of());
      assertEquals(List.of(GAP_122), round2.gaps());
    }

    @Test
    void aFreshGapNamingAnUnreadIssueIsStillRewrittenToARead() {
      var carry = carry(List.of("#120", "#122"));

      var applied = carry.apply(summary(List.of(GAP_122), List.of()));

      // The call never read #122, so its own gap is held to the issue it did read.
      assertFalse(
          applied.descriptionGaps().contains(GAP_122), applied.descriptionGaps().toString());
    }
  }

  /**
   * A carried {@code Linked issue #N:} gap leaves once its issue no longer lists the criterion, but
   * only when an earlier round recorded that criterion for the issue (#1781). Anything else stays.
   */
  @Nested
  class ACriterionTheIssueNoLongerLists {

    private static final String CAP_CRITERION =
        "at most 8 open listings per seller per event, with a clear rejection";

    private static final String TTL_CRITERION = "expire listings past a configurable TTL";

    private static final String TTL_LINKED =
        "Linked issue #113: expire listings past a configurable TTL"
            + " — no changed file reads the setting.";

    private static final String TTL_BLANK =
        "Linked issue: expire listings past a configurable TTL — no changed file reads it.";

    private static final String TTL_GAP =
        "The description says the TTL is configurable, but it is a module constant.";

    private static final String TTL_ONLY =
        """
        Issues this pull request is linked to: #113

        ### Issue #113: Resale marketplace
        Linked by: a closing keyword in the PR body
        Acceptance criteria (from the issue):
        - [ ] expire listings past a configurable TTL
        """;

    private static ReviewResponse round(String issue, String... criteria) {
      var verdicts =
          Arrays.stream(criteria)
              .map(
                  criterion ->
                      new ReviewResponse.CriterionVerdict(
                          criterion, "unmet", "no check", issue, "7a88113"))
              .toList();
      return ReviewResponse.builder().linkedIssueCriteria(verdicts).build();
    }

    private static List<String> carried(
        String linkedIssues, List<ReviewResponse> earlier, String... gaps) {
      var body =
          "## 🤖 ThrillhouseBot PR Summary\n\n### ⚠️ Description vs. Implementation\n"
              + "The PR description or its linked issue does not fully match the change:\n"
              + Stream.of(gaps).map(gap -> "- " + gap).collect(Collectors.joining("\n"))
              + "\n";
      return DescriptionGapCarryover.of(
              List.of(summaryComment(body)), BOT, linkedIssues, null, true, earlier)
          .gaps();
    }

    @Test
    void aGapOnACriterionARoundRecordedAndTheIssueDroppedLeaves() {
      var earlier = List.of(round("#113", CAP_CRITERION, TTL_CRITERION));

      assertEquals(
          List.of(TTL_LINKED, TTL_GAP), carried(TTL_ONLY, earlier, CAP_GAP, TTL_LINKED, TTL_GAP));
      assertEquals(List.of(TTL_GAP), carried(TTL_ONLY, earlier, CAP_GAP, TTL_GAP));
    }

    @Test
    void aRoundStoredThroughOfRoundIsTheRecordTheDropReads() {
      var answered =
          List.of(
              new ReviewResponse.CriterionVerdict(CAP_CRITERION, "unmet", "no check", null, null),
              new ReviewResponse.CriterionVerdict(TTL_CRITERION, "unmet", "no check", null, null));
      var stored = LinkedIssueRecords.ofRound(answered, LINKED_113, "7a88113");
      var earlier = List.of(ReviewResponse.builder().linkedIssueCriteria(stored).build());

      assertEquals(
          TicketContextResolver.linkedKeys(LINKED_113),
          List.copyOf(LinkedIssueRecords.recordedCriteria(earlier).keySet()));
      assertEquals(List.of(TTL_GAP), carried(TTL_ONLY, earlier, CAP_GAP, TTL_GAP));
    }

    @Test
    void anIssueNumberCitedAfterTheColonDoesNotMakeTheGapAboutManyIssues() {
      var earlier = List.of(round("#113", CAP_CRITERION, TTL_CRITERION));
      var citing =
          "Linked issue #113: at most 8 open listings per seller per event, with a clear rejection"
              + " — the description says #299 is unchanged and the shape moves to #1773.";

      assertEquals(List.of(TTL_GAP), carried(TTL_ONLY, earlier, citing, TTL_GAP));
    }

    @Test
    void aGapNamingNoIssueIsAboutTheOnlyIssueRead() {
      var earlier = List.of(round("#113", CAP_CRITERION, TTL_CRITERION));
      var blankCap =
          "Linked issue: at most 8 open listings per seller per event with a clear rejection"
              + " — no file implements this cap.";

      assertEquals(List.of(TTL_BLANK), carried(TTL_ONLY, earlier, blankCap, TTL_BLANK));
      assertEquals(List.of(blankCap), carried(LINKED_TWO, List.of(round("#120", "x")), blankCap));
    }

    @Test
    void aGapStaysWhenNoRoundRecordedItsCriterion() {
      var gaps = new String[] {CAP_GAP, TTL_LINKED, TTL_BLANK};
      var expected = List.of(CAP_GAP, TTL_LINKED, TTL_BLANK);

      assertEquals(expected, carried(TTL_ONLY, List.of(), gaps));
      assertEquals(expected, carried(TTL_ONLY, List.of(round("#200", CAP_CRITERION)), gaps));
      var unkeyed =
          ReviewResponse.builder()
              .linkedIssueCriteria(
                  List.of(new ReviewResponse.CriterionVerdict(CAP_CRITERION, "unmet", "no check")))
              .build();
      assertEquals(expected, carried(TTL_ONLY, List.of(unkeyed), gaps));
      var unnamed =
          ReviewResponse.builder()
              .linkedIssueCriteria(
                  List.of(
                      new ReviewResponse.CriterionVerdict(null, "unmet", "no check", "#113", "a")))
              .build();
      assertEquals(expected, carried(TTL_ONLY, List.of(unnamed), gaps));
    }

    @Test
    void aGapTakenFromTheIssueBodyStays() {
      var fromProposedSolution =
          "Linked issue #113: inline finding header should include an optional compact confidence"
              + " pill when confidence is below HIGH — the header has no pill.";

      assertEquals(
          List.of(fromProposedSolution),
          carried(TTL_ONLY, List.of(round("#113", TTL_CRITERION)), fromProposedSolution));
    }

    @Test
    void aParaphraseOfAListedCriterionStays() {
      var issue =
          """
          Issues this pull request is linked to: #113

          ### Issue #113: Export
          Linked by: a closing keyword in the PR body
          Acceptance criteria (from the issue):
          - [ ] The exporter writes CSV files with a UTF-8 byte order mark
          """;
      var gap = "Linked issue #113: CSV export lacks a BOM — the exporter writes none.";

      assertEquals(
          List.of(gap),
          carried(
              issue,
              List.of(round("#113", "The exporter writes CSV files with a UTF-8 byte order mark")),
              gap));
    }

    @Test
    void aGapNamingTwoIssuesStaysWheneverOneOfThemCannotBeShownGone() {
      var gap =
          "Linked issue #120 or #122: reject request bodies over the limit with 413"
              + " — no handler does.";
      var oneEmpty =
          """
          Issues this pull request is linked to: #120, #122

          ### Issue #120: Upload limits
          Linked by: a closing keyword in the PR body
          Acceptance criteria (from the issue):
          - [ ] refuse archives larger than 64 MiB when unpacking
          ### Issue #122: Archive size
          Linked by: a closing keyword in the PR body
          Acceptance criteria: none marked in the issue (no task list and no "Acceptance criteria"
          section); its requirements, if any, are in the body.
          """;
      var oneUnread =
          """
          Issues this pull request is linked to: #120

          ### Issue #120: Upload limits
          Linked by: a closing keyword in the PR body
          Acceptance criteria (from the issue):
          - [ ] refuse archives larger than 64 MiB when unpacking
          """;
      var earlier = List.of(round("#120", "reject request bodies over the limit with 413"));

      assertEquals(List.of(gap), carried(oneEmpty, earlier, gap));
      assertEquals(List.of(gap), carried(oneUnread, earlier, gap));
    }

    @Test
    void aGapOnAnIssueWithNoCriteriaListedStays() {
      var noCriteria =
          "Issues this pull request is linked to: #113\n\n"
              + "### Issue #113: Resale marketplace\n"
              + "Linked by: a closing keyword in the PR body\n"
              + TicketContextResolver.NO_CRITERIA
              + "\n";

      assertEquals(
          List.of(CAP_GAP), carried(noCriteria, List.of(round("#113", CAP_CRITERION)), CAP_GAP));
    }

    @Test
    void aGapStaysWhenTheSectionCutItsCriteriaList() {
      var criteria =
          IntStream.rangeClosed(1, 23)
              .mapToObj(n -> "criterion number " + n + " of the issue")
              .toList();
      var shown =
          criteria.stream().limit(20).map(c -> "- [ ] " + c).collect(Collectors.joining("\n"));
      var cut =
          "Issues this pull request is linked to: #113\n\n"
              + "### Issue #113: Resale marketplace\n"
              + "Linked by: a closing keyword in the PR body\n"
              + TicketContextResolver.CRITERIA_HEADING
              + "\n"
              + shown
              + "\n- (3 more not shown)\n";
      var gap = "Linked issue #113: criterion number 23 of the issue — nothing implements it.";

      assertEquals(
          List.of(gap), carried(cut, List.of(round("#113", criteria.toArray(String[]::new))), gap));
    }

    @Test
    void aGapStaysWhenTheWholeSectionWasTruncated() {
      var truncated = TTL_ONLY + TicketContextResolver.TRUNCATION_NOTE + "\n";

      assertEquals(
          List.of(CAP_GAP),
          carried(truncated, List.of(round("#113", CAP_CRITERION, TTL_CRITERION)), CAP_GAP));
    }

    @Test
    void aGapInAnotherLanguageThanTheIssueStays() {
      var issue =
          """
          Issues this pull request is linked to: #113

          ### Issue #113: Alerts
          Linked by: a closing keyword in the PR body
          Acceptance criteria (from the issue):
          - [ ] Sellers are told by email
          """;
      var gap = "Linked issue #113: o vendedor recebe aviso por e-mail — nenhum arquivo envia.";

      assertEquals(
          List.of(gap), carried(issue, List.of(round("#113", "Sellers are told by email")), gap));
    }

    @Test
    void aGapWithNoLinkedIssueSectionOrNoRecordStaysAsItIs() {
      var gaps = List.of(CAP_GAP, TTL_LINKED, TTL_GAP);
      var recorded = Map.of("#113", List.of(CAP_CRITERION));

      assertEquals(gaps, DescriptionGapCarryover.stillListed(gaps, "", recorded));
      assertEquals(gaps, DescriptionGapCarryover.stillListed(gaps, null, recorded));
      assertEquals(gaps, DescriptionGapCarryover.stillListed(gaps, TTL_ONLY, Map.of()));
      var unread = List.of("Linked issue #200: expire listings past a TTL — not implemented.");
      assertEquals(unread, DescriptionGapCarryover.stillListed(unread, TTL_ONLY, recorded));
    }
  }

  @Nested
  class LinkedIssueNumbers {

    @Test
    void anEchoedCountBecomesTheOnlyLinkedIssue() {
      // #923: ThrillhouseBot-test#128 was linked to #114 and reported against "#1", the count the
      // section's first line used to print.
      var linked114 = LINKED_113.replace("#113", "#114");
      var echoed = "Linked issue #1: at most 8 open listings per seller — not implemented.";

      assertEquals(
          List.of("Linked issue #114: at most 8 open listings per seller — not implemented."),
          DescriptionGapCarryover.withLinkedIssueNumbers(List.of(echoed), linked114));
      assertEquals(
          List.of("Linked issue #114: no number given"),
          DescriptionGapCarryover.withLinkedIssueNumbers(
              List.of("Linked issue: no number given"), linked114));
    }

    @Test
    void aLinkedNumberAndEveryOtherGapAreLeftAlone() {
      var gaps = List.of(CAP_GAP, "The PR says X; it does Y.");

      assertEquals(gaps, DescriptionGapCarryover.withLinkedIssueNumbers(gaps, LINKED_113));
      // No linked-issue section this round: nothing to check the number against.
      var echoed = List.of("Linked issue #1: something");
      assertEquals(echoed, DescriptionGapCarryover.withLinkedIssueNumbers(echoed, ""));
    }

    @Test
    void withSeveralLinkedTheIssueWhoseCriteriaMatchIsChosen() {
      var gap = "Linked issue #2: refuse archives larger than 64 MiB — the unpacker has no limit.";

      assertEquals(
          List.of(
              "Linked issue #122: refuse archives larger than 64 MiB — the unpacker has no limit."),
          DescriptionGapCarryover.withLinkedIssueNumbers(List.of(gap), LINKED_TWO));
    }

    @Test
    void onlyTheCriterionPicksTheIssueNotTheEvidence() {
      // The evidence after the dash reads like #120's criterion; the criterion is #122's.
      var gap =
          "Linked issue #9: refuse archives larger than 64 MiB — the upload handler rejects"
              + " request bodies over the limit with 413 instead";

      assertEquals(
          List.of(gap.replace("#9", "#122")),
          DescriptionGapCarryover.withLinkedIssueNumbers(List.of(gap), LINKED_TWO));
    }

    @Test
    void theFirstLinkedIssueCanWinOutright() {
      var gap = "Linked issue #3: reject request bodies over the limit with 413 — no check.";

      assertEquals(
          List.of("Linked issue #120: reject request bodies over the limit with 413 — no check."),
          DescriptionGapCarryover.withLinkedIssueNumbers(List.of(gap), LINKED_TWO));
    }

    @Test
    void twoLinkedIssuesMatchingEquallyAreBothNamed() {
      // Both sections carry "Linked by: a closing keyword", and nothing else of the criterion.
      var gap = "Linked issue #3: closing keyword — none.";

      assertEquals(
          List.of("Linked issue #120 or #122: closing keyword — none."),
          DescriptionGapCarryover.withLinkedIssueNumbers(List.of(gap), LINKED_TWO));
    }

    @Test
    void anIssueScoringBelowTyingLeadersIsNotNamed() {
      // #120 and #124 both carry the criterion's words; #122, between them, carries none of them.
      var three =
          LINKED_TWO.replace("#120, #122", "#120, #122, #124")
              + "### Issue #124: Upload limits again\n"
              + "- [ ] reject request bodies over the limit with 413\n";
      var gap = "Linked issue #9: reject request bodies over the limit with 413 — no check.";

      assertEquals(
          List.of(
              "Linked issue #120 or #124: reject request bodies over the limit with 413 — no check."),
          DescriptionGapCarryover.withLinkedIssueNumbers(List.of(gap), three));
    }

    @Test
    void aKeyThatPrefixesAnotherFindsItsOwnSection() {
      // "#12" is a prefix of "#123", rendered first; #12 has no title, so its heading ends the
      // line.
      var section =
          """
          Issues this pull request is linked to: #123, #12

          ### Issue #123: Archive size
          - [ ] refuse archives larger than 64 MiB when unpacking
          ### Issue #12
          - [ ] reject request bodies over the limit with 413
          """;
      var gap = "Linked issue #9: reject request bodies over the limit with 413 — no check.";

      assertEquals(
          List.of(gap.replace("#9", "#12")),
          DescriptionGapCarryover.withLinkedIssueNumbers(List.of(gap), section));
      var archive = "Linked issue #9: refuse archives larger than 64 MiB — no check.";
      assertEquals(
          List.of(archive.replace("#9", "#123")),
          DescriptionGapCarryover.withLinkedIssueNumbers(List.of(archive), section));
    }

    @Test
    void withSeveralLinkedAndNoClearMatchEveryLinkedIssueIsNamed() {
      var gap = "Linked issue #9: documentation — nothing added.";

      var checked = DescriptionGapCarryover.withLinkedIssueNumbers(List.of(gap), LINKED_TWO);

      assertEquals(List.of("Linked issue #120 or #122: documentation — nothing added."), checked);
      assertEquals(
          Set.of("#120", "#122"), DescriptionGapCarryover.keyOf(checked.getFirst()).issues());
      // A section missing an issue's heading gives that issue no words to match on.
      var headless = "Issues this pull request is linked to: #120, #122\n";
      assertEquals(
          List.of("Linked issue #120 or #122: documentation — nothing added."),
          DescriptionGapCarryover.withLinkedIssueNumbers(List.of(gap), headless));
    }
  }

  @Nested
  class ThePromptSection {

    @Test
    void nothingCarriedAsksNothing() {
      assertEquals("", DescriptionGapCarryover.Carry.NONE.promptSection());
    }

    @Test
    void eachCarriedGapIsLabelledFencedAndClipped() {
      var longGap = "x".repeat(DescriptionGapCarryover.MAX_PROMPT_GAP_CHARS + 50);
      var section =
          new DescriptionGapCarryover.Carry(List.of(CAP_GAP, longGap), LINKED_113).promptSection();

      assertTrue(section.startsWith(PrReviewPrompts.CARRIED_GAPS_REQUEST), section);
      assertTrue(section.contains(PromptTemplateEscaper.fencePrefix()), section);
      assertTrue(section.contains("G1: " + CAP_GAP + "\n"), section);
      assertTrue(section.contains("G2: " + "x".repeat(100)), section);
      assertFalse(section.contains(longGap), section);
    }
  }

  @Nested
  class Applying {

    @Test
    void aMissingSectionReadsAsNone() {
      assertEquals("", new DescriptionGapCarryover.Carry(List.of(), null).linkedIssues().section());
      assertEquals(
          TicketContextResolver.LinkedIssues.NONE,
          new DescriptionGapCarryover.Carry(
                  List.of(), (TicketContextResolver.LinkedIssues) null, null, false, null)
              .linkedIssues());
    }

    @Test
    void aDegradedRoundKeepsTheCarriedGapsInASummaryOfTheirOwn() {
      var kept = new DescriptionGapCarryover.Carry(List.of(CAP_GAP), LINKED_113).apply(null);

      assertEquals(List.of(CAP_GAP), kept.descriptionGaps());
      assertNull(kept.prPurpose());
      assertNull(DescriptionGapCarryover.Carry.NONE.apply(null));
    }

    @Test
    void theAddressedLabelsAreSpentOnTheMerge() {
      var carry = new DescriptionGapCarryover.Carry(List.of(CAP_GAP), LINKED_113);

      var applied = carry.apply(summary(List.of("Linked issue #1: TTL — missing"), List.of("G1")));

      assertEquals(List.of("Linked issue #113: TTL — missing"), applied.descriptionGaps());
      assertEquals(List.of(), applied.addressedGaps());
    }
  }

  /**
   * The rounds as a maintainer sees them: the round-1 summary is posted, and round 2 reads it back
   * from the conversation while its own summary call drops the linked-issue gap and returns only a
   * gap that restates a finding (ThrillhouseBot-test#123 and four more, #923).
   */
  @Nested
  class AcrossRounds {

    private final PrSummaryGenerator generator = new PrSummaryGenerator(false);

    private static final Finding HARDCODED_KEY =
        new Finding(
            RiskLevel.HIGH,
            Confidence.HIGH,
            "python/marketplace/config.py",
            5,
            "PAYMENT_API_KEY is hardcoded instead of read from the environment",
            "The documented PAYMENT_API_KEY setting is a module constant.",
            "PAYMENT_API_KEY = 'x'",
            null);

    /** The description gap round 2 returned: it restates the finding, so it collapses. */
    private static final String RESTATING_GAP =
        "The description documents PAYMENT_API_KEY as configurable, but PAYMENT_API_KEY is"
            + " hardcoded instead of read from the environment.";

    /** The bullet naming {@link #HARDCODED_KEY} in the section, once a gap collapsed onto it. */
    private static final String FINDING_BULLET =
        "- "
            + PrSummaryGenerator.GAP_FINDING_PREFIX
            + ReadBackMarkers.GAP_FINDING
            + "PAYMENT_API_KEY is hardcoded instead of read from the environment"
            + " (`python/marketplace/config.py:5`)"
            + ReadBackMarkers.GAP_FINDING
            + "\n";

    private String render(ReviewResponse.Summary aiSummary) {
      var result =
          ReviewResult.builder(
                  List.of(HARDCODED_KEY), ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
              .highCount(1)
              .highestRisk(RiskLevel.HIGH)
              .build();
      return generator.generate(3, 40, 0, List.of(), aiSummary, result);
    }

    private static String posted(String rendered) {
      return PrSummaryGenerator.SUMMARY_MARKER + "\n" + rendered;
    }

    @Test
    void theRoundOneLinkedIssueGapSurvivesRoundTwo() {
      var round1 =
          render(
              new DescriptionGapCarryover.Carry(List.of(), LINKED_113)
                  .apply(summary(List.of(CAP_GAP), List.of())));
      assertTrue(round1.contains("- " + CAP_GAP + "\n"), round1);

      var conversation = List.of(comment("thrillhousebot[bot]", posted(round1)));
      var carry = DescriptionGapCarryover.of(conversation, BOT, LINKED_113);
      assertEquals(List.of(CAP_GAP), carry.gaps());
      var round2 = render(carry.apply(summary(List.of(RESTATING_GAP), List.of())));

      assertTrue(round2.contains("- " + CAP_GAP + "\n"), round2);
      assertFalse(round2.contains(RESTATING_GAP), round2);
      assertTrue(round2.contains(FINDING_BULLET), round2);
      assertTrue(
          round2.contains("The PR description or its linked issue does not fully match"), round2);

      // Round 3 finds it still carried, and the call names it resolved: only then does it go.
      var round3Carry =
          DescriptionGapCarryover.of(
              List.of(comment("thrillhousebot[bot]", posted(round2))), BOT, LINKED_113);
      assertEquals(List.of(CAP_GAP), round3Carry.gaps());
      var round3 =
          render(
              round3Carry.apply(
                  summary(List.of(), List.of("G1: service.py now rejects a ninth listing"))));
      assertFalse(round3.contains(CAP_GAP), round3);
      assertFalse(round3.contains(PrSummaryGenerator.GAPS_HEADING), round3);
    }

    @Test
    void theGapsSurviveARoundThatWordsTheSectionDifferently() {
      var round1 =
          reworded(
              render(
                  new DescriptionGapCarryover.Carry(List.of(), LINKED_113)
                      .apply(summary(List.of(CAP_GAP), List.of()))));
      var carry =
          DescriptionGapCarryover.of(
              List.of(comment("thrillhousebot[bot]", posted(round1))), BOT, LINKED_113);
      assertEquals(List.of(CAP_GAP), carry.gaps());

      var round2 = reworded(render(carry.apply(summary(List.of(RESTATING_GAP), List.of()))));
      var conversation = List.of(comment("thrillhousebot[bot]", posted(round2)));

      assertEquals(
          List.of(CAP_GAP), DescriptionGapCarryover.of(conversation, BOT, LINKED_113).gaps());
      assertEquals(
          java.util.Set.of(
              "PAYMENT_API_KEY is hardcoded instead of read from the environment"
                  + " (`python/marketplace/config.py:5`)"),
          DescriptionGapCarryover.previousFindingReferences(conversation, BOT));
    }

    private static String reworded(String rendered) {
      var other =
          rendered
              .replace(PrSummaryGenerator.GAPS_HEADING, "### ⚠️ Descrição vs. Implementação")
              .replace(PrSummaryGenerator.GAP_FINDING_PREFIX, "Relatado como achado abaixo: ");
      assertFalse(other.contains(PrSummaryGenerator.GAPS_HEADING), other);
      return other;
    }

    @Test
    void theBoilerplateNeverStandsInForAnUnreportedGap() {
      // Every gap the round itself returned collapses onto the finding; the carried gap does not,
      // so the section lists it rather than claiming every mismatch is a finding below.
      var carry = new DescriptionGapCarryover.Carry(List.of(CAP_GAP), LINKED_113);

      var rendered = render(carry.apply(summary(List.of(RESTATING_GAP), List.of())));

      assertFalse(rendered.contains("is reported as a finding below"), rendered);
      assertTrue(rendered.contains(CAP_GAP), rendered);

      // With nothing carried and the round's gap restating the finding, the section names that
      // finding rather than claiming, unnamed, that some finding below covers it (#964).
      var collapsed =
          render(
              DescriptionGapCarryover.Carry.NONE.apply(summary(List.of(RESTATING_GAP), List.of())));
      assertTrue(collapsed.contains(FINDING_BULLET), collapsed);
      assertFalse(collapsed.contains("is reported as a finding below"), collapsed);
    }

    @Test
    void anEchoedLabelNeverReachesTheSectionAndTheCarriedGapStaysOnce() {
      // #970: round 3 echoed the carried gap's label into description_gaps, as "G1: <gap>" (#185)
      // and as a bare "G1" (#186). Neither label is rendered, and the echoed gap is the carried
      // one reported again, so it is listed once.
      var carry = new DescriptionGapCarryover.Carry(List.of(CAP_GAP), LINKED_113);

      var rendered = render(carry.apply(summary(List.of("G1", "G1: " + CAP_GAP), List.of())));

      assertTrue(rendered.contains("- " + CAP_GAP + "\n"), rendered);
      assertFalse(rendered.contains("G1"), rendered);
      assertEquals(1, rendered.split(java.util.regex.Pattern.quote(CAP_GAP), -1).length - 1);
    }

    @Test
    void aCarriedLabelUsedAsTheSubjectNeverReachesTheSection() {
      // #974: ThrillhouseBot-test#203 round 2 carried two gaps and the call answered
      // "G2 stands partially unaddressed: <gap>"; the label must not reach the reader.
      var ciGap = "The description omits the deployment/CI half (Dockerfile, workflow).";
      var carry =
          new DescriptionGapCarryover.Carry(
              List.of(CAP_GAP, "The description says CI publishes the image, but no job does."),
              LINKED_113);

      var rendered =
          render(
              carry.apply(
                  summary(
                      List.of(
                          "G2 stands partially unaddressed: the description omits the"
                              + " deployment/CI half (Dockerfile, workflow).",
                          "The TTL is a constant, as in G1.",
                          "The TTL is never read (G1, still not addressed)."),
                      List.of())));

      assertTrue(rendered.contains("- " + ciGap + "\n"), rendered);
      assertTrue(rendered.contains("- The TTL is a constant.\n"), rendered);
      // #974: ThrillhouseBot-test#206 round 2 put the label in a parenthetical with a remark.
      assertTrue(rendered.contains("- The TTL is never read (still not addressed).\n"), rendered);
      assertFalse(rendered.contains("G2"), rendered);
      assertFalse(rendered.contains("G1"), rendered);
    }

    @Test
    void withNothingCarriedAGapAboutTheG1CollectorIsLeftAsWritten() {
      // #974: no labels were issued, so "G1" can only be the garbage collector.
      var gap = "G1 GC is named in the description, but the JVM flags select ZGC.";

      var applied = DescriptionGapCarryover.Carry.NONE.apply(summary(List.of(gap), List.of()));

      assertEquals(List.of(gap), applied.descriptionGaps());
    }

    @Test
    void aGapWhoseIssueIsNoLongerLinkedIsNotCarried() {
      var round1 = render(summary(List.of(CAP_GAP), List.of()));
      var conversation = List.of(comment("thrillhousebot[bot]", posted(round1)));

      var carry = DescriptionGapCarryover.of(conversation, BOT, LINKED_113.replace("#113", "#140"));

      assertEquals(List.of(), carry.gaps());
      assertEquals(
          List.of(),
          DescriptionGapCarryover.of(List.of(), BOT, LINKED_113).gaps(),
          "a first round has no summary to carry from");
    }
  }

  /**
   * How linked-issue gaps and gap labels are read: each shape with the reading it must get (the
   * readings the single backtracking patterns gave before the linked-issue one was split into a
   * head and an issue-number list and both had their blanks made possessive), and a long run of
   * blanks read in linear time.
   */
  @Nested
  class ShapeReading {

    private static final Pattern DIGITS = Pattern.compile("\\d+");

    private static String digits(String text) {
      return text == null
          ? ""
          : String.join(" ", DIGITS.matcher(text).results().map(r -> r.group()).toList());
    }

    static Stream<Arguments> linkedIssueGaps() {
      return Stream.of(
          Arguments.of("Linked issue #113: x", true, "113", " x"),
          Arguments.of("Linked issues #113, #114: x", true, "113 114", " x"),
          Arguments.of("linked issue 113 or 114: x", true, "113 114", " x"),
          Arguments.of("Linked issue #1/#2 and #3: x", true, "1 2 3", " x"),
          Arguments.of("Linked issue: x", true, "", " x"),
          Arguments.of("Linked issue text says: retries are optional", false, "", ""),
          Arguments.of("Linked issues#5:x", true, "5", "x"),
          Arguments.of("  Linked\n issue\t#5 :x\ny", true, "5", "x\ny"),
          Arguments.of("Linked issue #5,: x", false, "", ""),
          Arguments.of("Linked issue ,#5: x", false, "", ""),
          Arguments.of("Linked issue #5 #6: x", false, "", ""),
          Arguments.of("Linked issue #: x", false, "", ""),
          Arguments.of("Linked issue ##5: x", false, "", ""),
          Arguments.of("Linked issue 1,2,3,4,5,6,7,8,9,10: x", true, "1 2 3 4 5 6 7 8 9 10", " x"),
          Arguments.of("Linked issue 1,2,3,4,5,6,7,8,9,10,11: x", false, "", ""),
          Arguments.of("Linked issuess #5: x", false, "", ""),
          Arguments.of("Linked issue #5 OR #6 And #7: x", true, "5 6 7", " x"),
          Arguments.of("Linked issue #5 order: x", false, "", ""),
          Arguments.of("Linked issue #5: a: b", true, "5", " a: b"),
          Arguments.of("linkedissue #5: x", false, "", ""),
          Arguments.of("Linked issue #5", false, "", ""),
          Arguments.of("Not a linked issue #5: x", false, "", ""),
          Arguments.of("Linked issue #5andor#6: x", false, "", ""),
          Arguments.of("Linked issue 5and6: x", true, "5 6", " x"),
          Arguments.of("Linked issue 5 / / 6: x", false, "", ""),
          Arguments.of("Linked issue  :", true, "", ""));
    }

    @ParameterizedTest
    @MethodSource("linkedIssueGaps")
    void linkedIssueGapsAreReadAsExpected(String gap, boolean matches, String issues, String rest) {
      var read = DescriptionGapCarryover.linkedIssueGap(gap);
      assertEquals(matches, read != null, gap);
      if (read != null) {
        assertEquals(issues, digits(read.group(1)), gap);
        assertEquals(rest, read.group(2), gap);
      }
    }

    static Stream<Arguments> gapLabels() {
      return Stream.of(
          Arguments.of("G2", "2"),
          Arguments.of("[G2]", "2"),
          Arguments.of(" [ g 12 ] x", "12"),
          Arguments.of("G1234", null),
          Arguments.of("G12a", null),
          Arguments.of("xG2", null),
          Arguments.of("[[G2]", null),
          Arguments.of("G 2: done", "2"),
          Arguments.of("g", null),
          Arguments.of("", null),
          Arguments.of(" \n G7", "7"),
          Arguments.of("[ G", null),
          Arguments.of("G2-specific", "2"));
    }

    @ParameterizedTest
    @MethodSource("gapLabels")
    void gapLabelsAreReadAsExpected(String entry, String label) {
      var matcher = DescriptionGapCarryover.LABEL_REFERENCE.matcher(entry);
      if (label == null) {
        assertFalse(matcher.find(), entry);
      } else {
        assertTrue(matcher.find(), entry);
        assertEquals(label, matcher.group(1), entry);
      }
    }

    @Test
    void longBlankRunsAreReadInLinearTime() {
      var blanks = " ".repeat(200_000);
      assertTimeoutPreemptively(
          Duration.ofSeconds(5),
          () -> {
            assertEquals(
                Set.of(), DescriptionGapCarryover.keyOf("Linked issue" + blanks + "x").issues());
            assertEquals(
                Set.of(), DescriptionGapCarryover.keyOf("Linked issue" + blanks + ":x").issues());
            assertEquals(
                Set.of(),
                DescriptionGapCarryover.keyOf("Linked issue #1" + blanks + "x: y").issues());
            assertEquals(
                Set.of("#1", "#2"),
                DescriptionGapCarryover.keyOf("Linked issue #1" + blanks + "or 2" + blanks + ": y")
                    .issues());
            assertEquals(
                Set.of(),
                DescriptionGapCarryover.addressedPositions(
                    List.of(blanks + "x"), List.of("a gap")));
          });
    }
  }

  /** The gap screen and the unchanged-head hold, through a round's carry (#946, #964). */
  @Nested
  class ScreeningAndHolding {

    /** ThrillhouseBot-test#159's PR text. */
    private static final String PR_TEXT =
        """
        Title: feat(rust): bookings
        Description:
        The README moves to `docs/RUST-V10.md` unchanged.
        Notification emails are sent to subscribers as soon as an episode goes live.
        """;

    private static final String MISQUOTE =
        "PR description claims '[t]he README moves to docs/RUST-VEV10.md unchanged' — the rename"
            + " is to docs/RUST-V10.md";

    private static final String EMAIL_GAP =
        "The PR description states \"Notification emails are sent to subscribers as soon as an"
            + " episode goes live\", but no changed file sends email.";

    private static final String DOCS_GAP =
        "The configuration doc's TRACKED_PORTS example uses a space separator.";

    private List<IssueComment> listing(String... gaps) {
      var body = new StringBuilder(PrSummaryGenerator.GAPS_HEADING).append("\nIntro:\n");
      for (var gap : gaps) {
        body.append("- ").append(gap).append('\n');
      }
      return List.of(summaryComment(body.append("\n### Changes Overview\n").toString()));
    }

    @Test
    void aMisquotingGapTheCallReturnsIsDropped() {
      var carry = DescriptionGapCarryover.of(List.of(), BOT, LINKED_113, PR_TEXT, false);

      var applied = carry.apply(summary(List.of(MISQUOTE, EMAIL_GAP, DOCS_GAP), List.of()));

      assertEquals(List.of(EMAIL_GAP), applied.descriptionGaps());
    }

    @Test
    void aMisquoteCarriedFromTheRoundBeforeIsDroppedOnReRead() {
      // #946: round 1 listed the misquote and round 2 carried it over unchanged.
      var carry =
          DescriptionGapCarryover.of(listing(MISQUOTE, CAP_GAP), BOT, LINKED_113, PR_TEXT, false);
      assertEquals(List.of(MISQUOTE, CAP_GAP), carry.gaps());

      assertEquals(List.of(CAP_GAP), carry.apply(summary(List.of(), List.of())).descriptionGaps());
      // A round with no summary answer screens what it carries too.
      assertEquals(List.of(CAP_GAP), carry.apply(null).descriptionGaps());
      var onlyMisquote = DescriptionGapCarryover.of(listing(MISQUOTE), BOT, "", PR_TEXT, false);
      assertNull(onlyMisquote.apply(null));
    }

    @Test
    void onTheHeadThePreviousRoundReviewedTheCallCannotResolveACarriedGap() {
      // ThrillhouseBot-test#216: three rounds on one head; round 2 dropped the open #117
      // criterion and round 3 the email claim, each on the call's say-so.
      var carry =
          DescriptionGapCarryover.of(listing(CAP_GAP, EMAIL_GAP), BOT, LINKED_113, PR_TEXT, true);

      var applied =
          carry.apply(summary(List.of(), List.of("G1: SchedulerTest covers it", "G2: done")));

      assertEquals(List.of(CAP_GAP, EMAIL_GAP), applied.descriptionGaps());
    }

    @Test
    void onAMovedHeadTheCallStillResolvesOne() {
      var carry =
          DescriptionGapCarryover.of(listing(CAP_GAP, EMAIL_GAP), BOT, LINKED_113, PR_TEXT, false);

      var applied = carry.apply(summary(List.of(), List.of("G1: store.py now caps listings")));

      assertEquals(List.of(EMAIL_GAP), applied.descriptionGaps());
    }

    private static final String OMISSION_GAP =
        "The description never mentions 'the Redis cache layer', which the change adds.";

    private static final String UNQUOTED_OMISSION_GAP =
        "The description does not cover the new retry budget setting.";

    /** {@link #listing} as a round that judged its gaps against {@code prText} posts it. */
    private List<IssueComment> listingJudgedAgainst(String prText, String... gaps) {
      var body = listing(gaps).getFirst().body();
      return List.of(
          comment(
              "thrillhousebot[bot]",
              body.replaceFirst(
                  "\n",
                  Matcher.quoteReplacement(
                      "\n" + DescriptionGapCarryover.prTextMarker(prText) + "\n"))));
    }

    @Test
    void aCarriedOmissionLeavesOnTheSameHeadOnceTheEditedDescriptionHoldsIt() {
      // #1064: the author answered "the description omits X" by editing only the description.
      var edited = PR_TEXT + "It adds the Redis cache layer in front of the store.\n";
      var carry =
          DescriptionGapCarryover.of(
              listingJudgedAgainst(PR_TEXT, OMISSION_GAP, CAP_GAP), BOT, LINKED_113, edited, true);

      assertTrue(carry.prTextChanged());
      assertEquals(List.of(CAP_GAP), carry.apply(summary(List.of(), List.of())).descriptionGaps());
      assertEquals(List.of(CAP_GAP), carry.apply(null).descriptionGaps());
    }

    @Test
    void anUnchangedDescriptionKeepsTheHold() {
      var carry =
          DescriptionGapCarryover.of(
              listingJudgedAgainst(PR_TEXT, OMISSION_GAP, UNQUOTED_OMISSION_GAP),
              BOT,
              LINKED_113,
              PR_TEXT.replace("  ", " ").replace(".", ". "),
              true);

      var applied = carry.apply(summary(List.of(), List.of("G1", "G2: the PR covers it")));

      assertFalse(carry.prTextChanged());
      assertEquals(List.of(OMISSION_GAP, UNQUOTED_OMISSION_GAP), applied.descriptionGaps());
    }

    @Test
    void anEditedDescriptionLeavesItsDescriptionGapsToTheCallButCarriesALinkedIssueOne() {
      // #1196: a description gap is judged afresh against the edited text, so it is neither asked
      // about nor carried; the linked-issue gap is, and on this head the call cannot resolve it.
      var edited = PR_TEXT + "A retry budget setting caps the attempts.\n";
      var carry =
          DescriptionGapCarryover.of(
              listingJudgedAgainst(PR_TEXT, UNQUOTED_OMISSION_GAP, CAP_GAP),
              BOT,
              LINKED_113,
              edited,
              true);

      assertEquals(List.of(CAP_GAP), carry.asked());
      assertTrue(carry.promptSection().contains("G1: " + CAP_GAP));
      assertFalse(carry.promptSection().contains(UNQUOTED_OMISSION_GAP));
      for (var addressed : List.of(List.<String>of(), List.of("G1"), List.of("G9"))) {
        assertEquals(
            List.of(CAP_GAP), carry.apply(summary(List.of(), addressed)).descriptionGaps());
      }
      // A gap the call still finds in the new text it reports again, and that one is listed.
      assertEquals(
          List.of(UNQUOTED_OMISSION_GAP, CAP_GAP),
          carry.apply(summary(List.of(UNQUOTED_OMISSION_GAP), List.of())).descriptionGaps());
    }

    @Test
    void onAMovedHeadTheEditedDescriptionsLinkedIssueGapCanStillBeResolved() {
      var carry =
          DescriptionGapCarryover.of(
              listingJudgedAgainst(PR_TEXT, UNQUOTED_OMISSION_GAP, CAP_GAP),
              BOT,
              LINKED_113,
              PR_TEXT + "More.\n",
              false);

      assertEquals(
          List.of(),
          carry
              .apply(summary(List.of(), List.of("G1: store.py now caps listings")))
              .descriptionGaps());
    }

    @Test
    void aRoundWithNoSummaryAnswerKeepsAnEditedDescriptionsGaps() {
      // No call judged the new text, so nothing was recomputed: the carried gaps stay.
      var carry =
          DescriptionGapCarryover.of(
              listingJudgedAgainst(PR_TEXT, UNQUOTED_OMISSION_GAP, CAP_GAP),
              BOT,
              LINKED_113,
              PR_TEXT + "More.\n",
              true);

      assertEquals(List.of(UNQUOTED_OMISSION_GAP, CAP_GAP), carry.apply(null).descriptionGaps());
    }

    /** ThrillhouseBot-test#297's PR text in round 1, when the body was empty. */
    private static final String SCALA_EMPTY =
        """
        Title: feat(scala): add cold-chain excursion tracker
        Description:
        """;

    /** The same PR text once the author set the body. */
    private static final String SCALA_EDITED =
        SCALA_EMPTY
            + """
            Adds a small Scala service that tracks temperature excursions for refrigerated \
            shipments.

            - Failed alert deliveries are retried up to three times with exponential backoff.
            - Includes a Dockerfile, CI workflow and `docs/CONFIG-SCALA.md`. The old README moves \
            to `docs/SCALA-V19.md`.

            Closes #283
            """;

    private static final String LINKED_283 =
        """
        Issues this pull request is linked to: #283

        ### Issue #283: Cold-chain excursion tracker (Scala)
        Linked by: a closing keyword in the PR body
        Acceptance criteria (from the issue):
        - [ ] `POST /readings` rejects batches larger than 500 readings with HTTP 413.
        """;

    /** Round 1's bullet, summary 6315203824. */
    private static final String DESCRIBES_ONLY =
        "The PR description provides no coverage of most of the change set: it describes only the"
            + " excursion tracker feature while the scope is 16 files including a new Dockerfile,"
            + " CI workflow, build config, config documentation and a full test suite.";

    private static final String BATCH_GAP =
        "Linked issue #283: '`POST /readings` rejects batches larger than 500 readings with HTTP"
            + " 413' — no changed file or finding shows any batch-size limit or 413 handling";

    private static final String BACKOFF_GAP =
        "The PR description states \"Failed alert deliveries are retried up to three times with"
            + " exponential backoff\", but AlertGateway.send makes a single attempt.";

    @Test
    void anEditedBodyIsJudgedAfreshOnTheSameHead() {
      // #1196, ThrillhouseBot-test#297: round 1 judged an empty body; round 2, on the same head,
      // read the body the author then set.
      var carry =
          DescriptionGapCarryover.of(
              listingJudgedAgainst(SCALA_EMPTY, DESCRIBES_ONLY),
              BOT,
              LINKED_283,
              SCALA_EDITED,
              true);

      assertTrue(carry.prTextChanged());
      assertEquals("", carry.promptSection());
      assertEquals(
          List.of(BATCH_GAP, BACKOFF_GAP),
          carry.apply(summary(List.of(BATCH_GAP, BACKOFF_GAP), List.of())).descriptionGaps());
    }

    @Test
    void aClaimCreditedToAnEmptyBodyIsNotCarriedOnceTheBodyExists() {
      // #1196, ThrillhouseBot-test#298: written against an empty body, which made no such claim.
      var implied =
          "The description implies the docker build works out of the box, but the Dockerfile"
              + " copies a wheel the build never produces.";
      var carry =
          DescriptionGapCarryover.of(
              listingJudgedAgainst(SCALA_EMPTY, implied), BOT, "", SCALA_EDITED, true);

      assertEquals(List.of(), carry.apply(summary(List.of(), List.of())).descriptionGaps());
    }

    @Test
    void aSummaryPostedBeforeTheFingerprintReadsAsUnchanged() {
      var carry =
          DescriptionGapCarryover.of(
              listing(OMISSION_GAP),
              BOT,
              LINKED_113,
              PR_TEXT + "Adds the Redis cache layer.",
              true);

      assertNull(carry.previousPrText());
      assertFalse(carry.prTextChanged());
      // Nor is a change read without this round's PR text.
      assertFalse(
          new DescriptionGapCarryover.Carry(
                  List.of(OMISSION_GAP),
                  TicketContextResolver.LinkedIssues.NONE,
                  null,
                  true,
                  "0123")
              .prTextChanged());
      assertEquals(
          List.of(OMISSION_GAP), carry.apply(summary(List.of(), List.of("G1"))).descriptionGaps());
    }

    @Test
    void theFingerprintIsTakenOverTheSameTextOnBothSides() {
      // The publisher fingerprints PromptSections.prContext(title, description); the carry reads
      // the summary call's prContext, the same text fenced by ReviewPromptAssembler and unfenced.
      var prContext = PromptSections.prContext("feat: bookings", "Adds the bookings service.");

      assertEquals(
          DescriptionGapCarryover.fingerprint(prContext),
          DescriptionGapCarryover.fingerprint(
              PromptTemplateEscaper.unfence(PromptTemplateEscaper.fence(prContext))));
    }

    @Test
    void theFingerprintIsReadFromTheMarkerLineOnly() {
      var marker = DescriptionGapCarryover.prTextMarker(PR_TEXT);

      assertEquals(
          DescriptionGapCarryover.fingerprint(PR_TEXT),
          DescriptionGapCarryover.markedFingerprint(
              PrSummaryGenerator.SUMMARY_MARKER + "\n  " + marker + "  \ny"));
      assertNull(DescriptionGapCarryover.markedFingerprint("no marker here"));
      assertThrows(
          IllegalStateException.class,
          () -> DescriptionGapCarryover.fingerprint("NO-SUCH-DIGEST", PR_TEXT));
      assertNull(
          DescriptionGapCarryover.markedFingerprint(DescriptionGapCarryover.PR_TEXT_MARKER_PREFIX));
      assertNotEquals(
          DescriptionGapCarryover.fingerprint(PR_TEXT),
          DescriptionGapCarryover.fingerprint(PR_TEXT + "More."));
      // The marker line is not read back as a gap.
      assertEquals(
          List.of(OMISSION_GAP),
          DescriptionGapCarryover.previousGaps(listingJudgedAgainst(PR_TEXT, OMISSION_GAP), BOT));
    }

    @Test
    void aClaimTheAuthorTookOutOfTheDescriptionLeavesEvenOnTheSameHead() {
      var carry =
          DescriptionGapCarryover.of(
              listing(EMAIL_GAP), BOT, "", PR_TEXT.replace("Notification", "No"), true);

      assertNull(carry.apply(null));
    }
  }

  @Test
  void aGapConcedingThereIsNoMismatchIsNotListedButAnUnmetLinkedCriterionIs() {
    // #1134, #1142 and #1141 summaries: the first two bullets say they are no gap; the third
    // reports an unmet criterion of linked issue #952 and stays, carried or fresh.
    var linked952 =
        """
        Issues this pull request is linked to: #952

        ### Issue #952: Findings backed by the diff or by CI
        Linked by: a reference in the PR body
        Acceptance criteria (from the issue):
        - [ ] The IaC scan drops a model finding on the same line and same rule
        """;
    var gaps =
        List.of(
            DescriptionGapScreenTest.DISCLOSED_1134,
            DescriptionGapScreenTest.NO_GAP_1142,
            DescriptionGapScreenTest.LINKED_1141);

    assertEquals(
        List.of(DescriptionGapScreenTest.LINKED_1141),
        new DescriptionGapCarryover.Carry(List.of(), linked952)
            .apply(summary(gaps, List.of()))
            .descriptionGaps());
    assertEquals(
        List.of(DescriptionGapScreenTest.LINKED_1141),
        new DescriptionGapCarryover.Carry(gaps, linked952)
            .apply(summary(List.of(), List.of()))
            .descriptionGaps());
  }

  @Test
  void aGapAssertingNothingIsNotListedFreshOrCarried() {
    // #1147 and #1137 summaries: each entry says only that the material cannot confirm a claim.
    var definite =
        "The description says retries are capped; `Client.java` retries forever, which the tests"
            + " cannot confirm.";
    var gaps =
        List.of(
            DescriptionGapScreenTest.UNCONFIRMED_1147,
            DescriptionGapScreenTest.UNCONFIRMED_1137,
            definite);

    assertEquals(
        List.of(definite),
        DescriptionGapCarryover.Carry.NONE.apply(summary(gaps, List.of())).descriptionGaps());
    assertEquals(
        List.of(definite),
        new DescriptionGapCarryover.Carry(gaps, "")
            .apply(summary(List.of(), List.of()))
            .descriptionGaps());
  }

  /**
   * A gap that guesses, or credits its claim to a review no finding backs, is not listed, fresh or
   * carried (#1127, PR #1124 summary comment 6200091800).
   */
  @Nested
  class GuessesAndUnbackedCredits {

    private static final String SPECULATIVE = DescriptionGapScreenTest.SPECULATIVE_1124;

    private static final String PR_TEXT = DescriptionGapScreenTest.PR_1124;

    /** A definite gap the diff shows. */
    private static final String DEFINITE =
        "The description says \"Every MUST is Met or N/A\"; `.bestpractices.json` answers"
            + " `dco_signoff` as Unmet.";

    private final PrSummaryGenerator generator = new PrSummaryGenerator(false);

    /** An approving round with no findings open, as the 19:10 `/review` of #1124 was. */
    private String renderApproved(ReviewResponse.Summary aiSummary) {
      var result =
          ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
              .highestRisk(RiskLevel.LOW)
              .build();
      return generator.generate(10, 489, 5, List.of(), aiSummary, result);
    }

    /** The #1124 summary comment's section, as the push review posted it. */
    private static List<IssueComment> postedRoundOne() {
      return List.of(
          summaryComment(
              DescriptionGapCarryover.prTextMarker(PR_TEXT)
                  + "\n## ThrillhouseBot PR Summary\n\n"
                  + PrSummaryGenerator.GAPS_HEADING
                  + "\nThe PR description does not fully match the change:\n- "
                  + SPECULATIVE
                  + "\n\n### Changes Overview\n"));
    }

    @Test
    void theEntryOf1124IsRemoved() {
      var carry = DescriptionGapCarryover.of(List.of(), BOT, "", PR_TEXT, false);

      assertEquals(
          List.of(), carry.apply(summary(List.of(SPECULATIVE), List.of())).descriptionGaps());
      // With no PR text known the guess is still judged.
      assertEquals(
          List.of(),
          DescriptionGapCarryover.Carry.NONE
              .apply(summary(List.of(SPECULATIVE), List.of()))
              .descriptionGaps());
    }

    @Test
    void aDefiniteDiffBackedGapIsKept() {
      var carry = DescriptionGapCarryover.of(List.of(), BOT, "", PR_TEXT, false);

      var applied = carry.apply(summary(List.of(SPECULATIVE, DEFINITE), List.of()));

      assertEquals(List.of(DEFINITE), applied.descriptionGaps());
      assertTrue(renderApproved(applied).contains("- " + DEFINITE + "\n"));
    }

    @Test
    void aSpeculativeEntryFromRoundOneIsNotShownAfterAnApprovingRoundTwoOnTheSameCommit() {
      var carry = DescriptionGapCarryover.of(postedRoundOne(), BOT, "", PR_TEXT, true);
      assertEquals(List.of(SPECULATIVE), carry.gaps());

      var round2 = renderApproved(carry.apply(summary(List.of(), List.of())));

      assertFalse(round2.contains(PrSummaryGenerator.GAPS_HEADING), round2);
      assertFalse(round2.contains("crypto_used_network"), round2);
      // A round whose summary call failed, and one with no PR text known, drop it as well.
      assertNull(carry.apply(null));
      var unscreened = DescriptionGapCarryover.of(postedRoundOne(), BOT, "");
      assertFalse(
          renderApproved(unscreened.apply(summary(List.of(), List.of())))
              .contains(PrSummaryGenerator.GAPS_HEADING));
    }

    @Test
    void aCarriedGapCreditingTheReviewLeavesWhenNoFindingBacksIt() {
      var credited =
          "The description says the DCO check covers every commit; a review pass flags that"
              + " `dco.yml` skips merge commits.";
      var carry = new DescriptionGapCarryover.Carry(List.of(credited), "");

      var round2 = renderApproved(carry.apply(summary(List.of(), List.of())));

      assertFalse(round2.contains(PrSummaryGenerator.GAPS_HEADING), round2);
    }
  }

  /** #1653: a carry holds its gaps to the linked issue in the review's language. */
  @Test
  void aCarryInPortugueseReadsAPortugueseCitation() {
    var issue =
        """
        Issues this pull request is linked to: #113

        ### Issue #113: Limite de anúncios
        Acceptance criteria (from the issue):
        - [ ] Cada vendedor pode publicar no máximo 8 anúncios ativos, e o cadastro não deve aceitar
          o nono.
        """;
    var gap = "A issue vinculada exige 'anúncios pagos ficam no topo da busca'.";
    var carry = new DescriptionGapCarryover.Carry(List.of(gap), issue, null, false);

    assertNull(
        carry.inLanguage(dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage.PT_BR).apply(null));
    assertEquals(List.of(gap), carry.apply(null).descriptionGaps());
    assertEquals("", carry.inLanguage(null).language());
  }
}
