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

import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.DESCRIPTION;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.FINDING;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.FIXED;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.KEY;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.LINE_20;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.PR_TITLE;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.REPLY;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.STALE;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.TITLE;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.body;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.diff;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.prText;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.FileChange;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #1701: a finding about the PR description sits on a line of code, and its author fixes it by
 * editing the description, so its file stays unchanged. The model's {@code resolved} on such a
 * finding stands once the description no longer holds the passage the finding quotes from it; a
 * finding about code keeps the content check (#1319).
 */
class DescriptionFindingStatusTest {

  private static final String RESOLVED_NOTE =
      "The description now dates the release 2026-12-08 and gives the timestamp as"
          + " 2026-12-08T16:09:40Z, matching pom.xml line 20.";

  /** The #1647 finding with its second passage attributed to the description as well. */
  private static final ReviewResponse.Finding TWO_CLAIMS =
      ReviewResponse.Finding.builder()
          .risk("low")
          .confidence("high")
          .file("pom.xml")
          .line(20)
          .title(TITLE)
          .description(
              "The PR description says the release is \"dated 2026-12-04\", and the PR description"
                  + " states that `project.build.outputTimestamp` goes \"from"
                  + " `2026-11-26T16:00:11Z` to `2026-12-04T21:11:59Z`\". The diff adds"
                  + " 2026-12-08T16:09:40Z on pom.xml line 20.")
          .suggestionOld(LINE_20)
          .build();

  private static ReviewResponse.PreviousFindingStatus resolved(ReviewResponse.Finding finding) {
    return new ReviewResponse.PreviousFindingStatus(1, "resolved", RESOLVED_NOTE, keyOf(finding));
  }

  private static ReviewResponse.PreviousFindingStatus heldUnder(
      ReviewResponse.Finding finding, String note) {
    return new ReviewResponse.PreviousFindingStatus(1, "unresolved", note, keyOf(finding));
  }

  private static String keyOf(ReviewResponse.Finding finding) {
    return SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title());
  }

  /** The screen of a round after the one that raised {@code finding}, given {@code prText}. */
  private static ModelStatusScreen screen(
      ReviewResponse.Finding finding, FileChange change, String prText) {
    return new ModelStatusScreen(
        new PriorListing(List.of(finding), List.of(0), 1), diff(change), Map.of(), prText);
  }

  /** What the screen makes of the model's {@code resolved} on {@code finding}. */
  private static ReviewResponse.PreviousFindingStatus screened(
      ReviewResponse.Finding finding, FileChange change, String prText) {
    return screen(finding, change, prText).screen(List.of(resolved(finding))).getFirst();
  }

  /** The #1647 finding raised again, on {@code line}, under a title of its own. */
  private static ReviewResponse.Finding onLine(int line) {
    return ReviewResponse.Finding.builder()
        .risk(FINDING.risk())
        .confidence(FINDING.confidence())
        .file(FINDING.file())
        .line(line)
        .title(FINDING.title() + " on line " + line)
        .description(FINDING.description())
        .build();
  }

  /** The #1647 finding with {@code risk} and {@code suggestionNew}. */
  private static ReviewResponse.Finding rated(String risk, String suggestionNew) {
    return ReviewResponse.Finding.builder()
        .risk(risk)
        .confidence("high")
        .file("pom.xml")
        .line(20)
        .title(TITLE)
        .description(DESCRIPTION)
        .suggestionOld(LINE_20)
        .suggestionNew(suggestionNew)
        .build();
  }

  // --- The screen ---

  /** A screen reads the PR text once, however many description findings it is asked about. */
  @Test
  void aScreenReadsThePrTextOnceForEveryDescriptionFinding() {
    var findings = List.of(FINDING, onLine(21), onLine(22));
    var statuses =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "resolved", RESOLVED_NOTE, keyOf(FINDING)),
            new ReviewResponse.PreviousFindingStatus(
                2, "resolved", RESOLVED_NOTE, keyOf(findings.get(1))),
            new ReviewResponse.PreviousFindingStatus(
                3, "resolved", RESOLVED_NOTE, keyOf(findings.get(2))));
    var screen =
        new ModelStatusScreen(
            new PriorListing(findings, List.of(0, 0, 0), 3),
            diff(FileChange.UNCHANGED),
            Map.of(),
            prText(FIXED));
    var before = DescriptionClaims.TEXT_READS.get();

    var screened = screen.screen(statuses);

    assertEquals(statuses, screened, "each resolved stands on the fixed description");
    assertEquals(1, DescriptionClaims.TEXT_READS.get() - before);
  }

  @Test
  void thePr1647ResolvedStandsOnceTheDescriptionNoLongerHoldsTheDateItQuotes() {
    assertEquals(KEY, SuggestionFormatter.findingKey("pom.xml", 20, TITLE), "the #1647 finding");
    var statuses = List.of(resolved(FINDING));

    var screened = screen(FINDING, FileChange.UNCHANGED, prText(FIXED)).screen(statuses);

    assertEquals(statuses, screened);
  }

  @Test
  void theDescriptionTheFindingWasRaisedOnStillDatesTheReleaseSoTheResolvedIsHeld() {
    assertEquals(
        heldUnder(FINDING, ModelStatusScreen.DESCRIPTION_HELD_NOTE),
        screened(FINDING, FileChange.UNCHANGED, prText(STALE)));
  }

  /**
   * The #1647 finding quotes two passages, and a cue attributes only the date to the description:
   * the timestamp's "from … to …" follows "goes", which says what the change does.
   */
  @Test
  void onlyAPassageACueAttributesToTheDescriptionIsWeighed() {
    assertEquals(List.of("dated 2026-12-04"), DescriptionGapScreen.prTextQuotes(DESCRIPTION));
    assertEquals(
        List.of("dated 2026-12-04", "from `2026-11-26T16:00:11Z` to `2026-12-04T21:11:59Z`"),
        DescriptionGapScreen.prTextQuotes(TWO_CLAIMS.description()));
  }

  @Test
  void aResolvedIsHeldWhileTheTextHoldsAnyPassageTheFindingAttributesToIt() {
    var stale = body(STALE);
    var dateFixed = stale.replace("dated 2026-12-04", "dated 2026-12-08");
    var stampFixed = stale.replace("`2026-12-04T21:11:59Z`", "`2026-12-08T16:09:40Z`");
    assertNotEquals(stale, dateFixed);
    assertNotEquals(stale, stampFixed);

    for (var text : List.of(stale, dateFixed, stampFixed)) {
      assertEquals(
          heldUnder(TWO_CLAIMS, ModelStatusScreen.DESCRIPTION_HELD_NOTE),
          screened(TWO_CLAIMS, FileChange.UNCHANGED, PromptSections.prContext(PR_TITLE, text)),
          text);
    }
    assertEquals(resolved(TWO_CLAIMS), screened(TWO_CLAIMS, FileChange.UNCHANGED, prText(FIXED)));
  }

  @Test
  void withNoPrTextTheResolvedIsHeldToItsFile() {
    for (var text : Arrays.asList(null, "", " \n\t")) {
      assertEquals(
          heldUnder(FINDING, ModelStatusScreen.CONTRADICTED_NOTE),
          screened(FINDING, FileChange.UNCHANGED, text),
          String.valueOf(text));
    }
  }

  @Test
  void aDescriptionFindingThatQuotesNothingFromTheTextIsHeldToItsFile() {
    var unquoted =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("high")
            .file("pom.xml")
            .line(20)
            .title(TITLE)
            .description(
                "The PR description says the release is dated 2026-12-04, while pom.xml line 20 adds"
                    + " 2026-12-08T16:09:40Z.")
            .suggestionOld(LINE_20)
            .build();
    // A quoted passage no cue attributes to the description: what the change does.
    var unattributed =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("high")
            .file("pom.xml")
            .line(20)
            .title(TITLE)
            .description(
                "The PR description gives another date, while `project.build.outputTimestamp` goes"
                    + " \"from `2026-11-26T16:00:11Z` to `2026-12-08T16:09:40Z`\" in pom.xml.")
            .suggestionOld(LINE_20)
            .build();

    for (var finding : List.of(unquoted, unattributed)) {
      assertTrue(DescriptionGapScreen.namesPrText(finding.title()), finding.title());
      assertEquals(
          heldUnder(finding, ModelStatusScreen.CONTRADICTED_NOTE),
          screened(finding, FileChange.UNCHANGED, prText(FIXED)),
          finding.description());
    }
  }

  @Test
  void aDescriptionFindingWithSuggestedCodeOrRatedHighIsHeldToItsFile() {
    var suggested =
        "        <project.build.outputTimestamp>2026-12-04T21:11:59Z</project.build.outputTimestamp>";

    for (var finding :
        List.of(
            rated("low", suggested),
            rated("high", null),
            rated("HIGH", null),
            rated("critical", null))) {
      assertEquals(
          heldUnder(finding, ModelStatusScreen.CONTRADICTED_NOTE),
          screened(finding, FileChange.UNCHANGED, prText(FIXED)),
          finding.risk() + " " + finding.suggestionNew());
      assertEquals(
          heldUnder(finding, ModelStatusScreen.CONTRADICTED_NOTE),
          screened(finding, FileChange.UNCHANGED, prText(STALE)),
          "the content check's note: " + finding.risk() + " " + finding.suggestionNew());
    }
    for (var finding : List.of(rated("medium", null), rated("low", " \n"))) {
      assertEquals(
          resolved(finding),
          screened(finding, FileChange.UNCHANGED, prText(FIXED)),
          finding.risk() + " " + finding.suggestionNew());
    }
  }

  @Test
  void aFindingTheRecognizerDoesNotMatchKeepsTodaysCheckWhateverTheTextSays() {
    // The PR description's passage is attributed, but the title states a defect of the code, not
    // a mismatch with the PR text: the description is only cited as the intent.
    var attributedOnly =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("high")
            .file("pom.xml")
            .line(20)
            .title("Release timestamp differs from the date given")
            .description(
                "The PR description says the release is \"dated 2026-12-04\", while pom.xml line 20"
                    + " adds 2026-12-08T16:09:40Z.")
            .suggestionOld(LINE_20)
            .build();
    var code =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("pom.xml")
            .line(20)
            .title("Build timestamp is read in local time")
            .description("The timestamp ends in Z, but the archive plugin reads it as local time.")
            .suggestionOld(LINE_20)
            .build();
    assertFalse(DescriptionGapScreen.prTextQuotes(attributedOnly.description()).isEmpty());

    for (var finding : List.of(attributedOnly, code)) {
      assertFalse(DescriptionGapScreen.namesPrText(finding.title()), finding.title());
      for (var text : Arrays.asList(prText(FIXED), prText(STALE), null)) {
        var at = finding.title() + " " + (text == null ? "no text" : text.length());
        assertEquals(
            heldUnder(finding, ModelStatusScreen.CONTRADICTED_NOTE),
            screened(finding, FileChange.UNCHANGED, text),
            at);
        assertEquals(resolved(finding), screened(finding, FileChange.CHANGED, text), at);
      }
    }
  }

  /**
   * With no comparison of the two heads, the #1322 rule reads the anchor: the line the finding sits
   * on is still in the diff and nothing was suggested, so only the fixed description lets the
   * {@code resolved} stand.
   */
  @Test
  void withNoComparisonTheResolvedStandsOnceTheDescriptionDropsWhatItQuotes() {
    assertTrue(diff(FileChange.UNKNOWN).isFindingPresent("pom.xml", LINE_20));

    assertEquals(resolved(FINDING), screened(FINDING, FileChange.UNKNOWN, prText(FIXED)));
    assertEquals(
        heldUnder(FINDING, ModelStatusScreen.DESCRIPTION_HELD_NOTE),
        screened(FINDING, FileChange.UNKNOWN, prText(STALE)));
    assertEquals(
        heldUnder(FINDING, ModelStatusScreen.CONTRADICTED_NOTE),
        screened(FINDING, FileChange.UNKNOWN, null));
  }

  /** The rule only lets a {@code resolved} stand: what stood before still stands. */
  @Test
  void aChangedFileOrAChangedFileTheFindingNamesStillLetsTheResolvedStand() {
    var changelogChanged =
        new DiffLineResolver(
            Map.of("pom.xml", Pr1647Fixture.POM_PATCH),
            List.of("pom.xml", "CHANGELOG.md"),
            DiffLineResolver.HeadFiles.NONE,
            (round, path) ->
                "CHANGELOG.md".equals(path) ? FileChange.CHANGED : FileChange.UNCHANGED);
    var named =
        new ModelStatusScreen(
            new PriorListing(List.of(FINDING), List.of(0), 1),
            changelogChanged,
            Map.of(),
            prText(STALE));

    assertEquals(resolved(FINDING), screened(FINDING, FileChange.CHANGED, prText(STALE)));
    assertEquals(List.of(resolved(FINDING)), named.screen(List.of(resolved(FINDING))));
  }

  // --- A round after the one that raised it, as the pipeline and the verdict run it ---

  private static final UnaryOperator<List<ReviewResponse.PreviousFindingStatus>> ALL_RESOLVED =
      statuses ->
          statuses.stream()
              .map(
                  s ->
                      new ReviewResponse.PreviousFindingStatus(
                          s.id(), "resolved", RESOLVED_NOTE, s.key()))
              .toList();

  /** Rounds that raised the #1647 finding, then got the maintainer's reply or none. */
  private static FollowUpRounds raised(boolean replied) {
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    rounds.round(List.of(FINDING));
    if (replied) {
      rounds.reply(FINDING, REPLY);
    }
    return rounds;
  }

  /**
   * L3-V1-01: a code defect that quotes another document, the code's own message, a sentence the
   * author deleted from the description under a linked issue's criterion, or the author's reply is
   * not about the PR text. The model reports it resolved on a head where nothing changed, and the
   * round keeps it open under the content check's note, as before #1701.
   */
  @Test
  void theReviewersCodeFindingsStayOpenThroughARound() {
    for (var finding :
        List.of(
            DescriptionClaimsTest.INPUT_DESCRIPTION,
            DescriptionClaimsTest.CODE_MESSAGE,
            DescriptionClaimsTest.LINKED_ISSUE,
            DescriptionClaimsTest.RACE)) {
      var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
      rounds.round(List.of(finding));
      rounds.prText = DescriptionClaimsTest.PR_TEXT;
      rounds.answer = ALL_RESOLVED;

      var second = rounds.round(List.of());

      var at = finding.title() + ": " + second.previousStatuses();
      assertEquals(0, second.resolvedPreviousCount(), at);
      assertEquals(
          ModelStatusScreen.CONTRADICTED_NOTE, second.previousStatuses().get(0).note(), at);
      assertEquals(List.of(finding.title()), rounds.open().stream().map(Finding::title).toList());
      assertNotEquals(ReviewState.APPROVE, second.reviewState(), at);
    }
  }

  /**
   * The model reports the #1647 finding resolved on a head where no file changed, after the
   * description was fixed, with the maintainer's reply on its thread or without it. The finding is
   * counted resolved, leaves the still-open set, its thread is one the publisher resolves, the
   * round stores {@code resolved}, and no note says a reply was weighed and the finding kept open.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aModelResolvedClosesThePr1647FindingOnceTheDescriptionIsFixed(boolean replied) {
    var rounds = raised(replied);
    rounds.prText = prText(FIXED);
    rounds.answer = ALL_RESOLVED;
    var ctx = rounds.context(List.of());

    var second = rounds.round(List.of());

    assertEquals(1, second.resolvedPreviousCount(), second.previousStatuses().toString());
    assertEquals(0, second.unresolvedPreviousCount());
    assertTrue(second.openPreviousFindings().isEmpty());
    assertTrue(rounds.open().isEmpty());
    assertEquals(ReviewState.APPROVE, second.reviewState());
    assertEquals("resolved", second.previousStatuses().get(0).status());
    assertNotNull(
        new FollowUpAnalyzer(TestMappers.strict())
            .matchFindingThreads(
                ctx.previousFindingsList(), ctx.inlineComments(), FollowUpRounds.BOT)
            .get(1),
        "the resolved status names a thread the publisher resolves");
    assertEquals(
        List.of("resolved"),
        second
            .recordedResponse(new ReviewResponse(List.of(), List.of(), null))
            .previousFindingsStatus()
            .stream()
            .map(ReviewResponse.PreviousFindingStatus::status)
            .toList());
    assertTrue(
        second.previousStatuses().stream()
            .noneMatch(
                s -> s.note() != null && s.note().startsWith(RebuttalContradiction.REPLY_LEAD_IN)),
        second.previousStatuses().toString());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aModelUnresolvedKeepsThePr1647FindingOpenOnTheFixedDescription(boolean replied) {
    var rounds = raised(replied);
    rounds.prText = prText(FIXED);

    var second = rounds.round(List.of());

    assertEquals(0, second.resolvedPreviousCount(), second.previousStatuses().toString());
    assertEquals(1, second.unresolvedPreviousCount());
    assertEquals(List.of(TITLE), rounds.open().stream().map(Finding::title).toList());
    assertEquals(
        List.of("unresolved"),
        second
            .recordedResponse(new ReviewResponse(List.of(), List.of(), null))
            .previousFindingsStatus()
            .stream()
            .map(ReviewResponse.PreviousFindingStatus::status)
            .toList());
  }

  /**
   * The model reports the finding resolved while the description still dates the release
   * 2026-12-04. It stays open, and the note says why: the description, not the file. With the
   * maintainer's reply on its thread the review body shows it as the reason the reply did not
   * settle the finding.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aModelResolvedOnTheStaleDescriptionIsHeldUnderItsOwnNote(boolean replied) {
    var rounds = raised(replied);
    rounds.prText = prText(STALE);
    rounds.answer = ALL_RESOLVED;

    var second = rounds.round(List.of());

    assertEquals(1, second.unresolvedPreviousCount(), second.previousStatuses().toString());
    assertEquals(List.of(TITLE), rounds.open().stream().map(Finding::title).toList());
    var note = second.previousStatuses().get(0).note();
    if (replied) {
      assertEquals(
          RebuttalContradiction.unsettledReplyNote(
              ModelStatusScreen.DESCRIPTION_HELD_NOTE, FollowUpRounds.BOT),
          note);
    } else {
      assertEquals(ModelStatusScreen.DESCRIPTION_HELD_NOTE, note);
    }
  }

  /**
   * L3-V1-07: the note is a sentence of its own, wherever it stands: on its own, and before what
   * the reply's lead-in adds after it, with one full stop between them. That names what settles the
   * finding, editing the description first (#1701).
   */
  @Test
  void theDescriptionNoteEndsItsSentence() {
    var rounds = raised(true);
    rounds.prText = prText(STALE);
    rounds.answer = ALL_RESOLVED;

    var note = rounds.round(List.of()).previousStatuses().get(0).note();

    assertEquals(
        "reported resolved, but the PR description still holds the passage this finding quotes.",
        ModelStatusScreen.DESCRIPTION_HELD_NOTE);
    assertEquals(
        "Reply on this finding's thread weighed, finding kept open: reported resolved, but the PR"
            + " description still holds the passage this finding quotes. To settle it, edit the"
            + " description, change the code, reply `@thrillhousebot resolved` on its thread, or"
            + " decline it on the PR conversation with `@thrillhousebot declined <path>:<line> —"
            + " <title>` and the reason on the next line.",
        note);
  }
}
