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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class SummarySurfaceDeduplicatorTest {

  private static Finding finding(String title) {
    return new Finding(RiskLevel.HIGH, "src/A.java", 1, title, "desc", null, null);
  }

  /** A medium-risk, low-confidence finding: routed out of the inline threads by the verifier. */
  private static Finding demoted(String title) {
    return new Finding(
        RiskLevel.MEDIUM, Confidence.LOW, "src/A.java", 1, title, "desc", null, null);
  }

  private static final String DISPATCH_GAP =
      "The PR description says the docs deploy now fails loudly instead of a silent miss, but the"
          + " publish-docs job exits 0 as soon as `gh workflow run` accepts the dispatch, so a"
          + " deploy-stage failure in the dispatched docs.yml run leaves release.yml green with no"
          + " signal.";

  private static final String DISPATCH_TITLE =
      "publish-docs exits 0 once the dispatch is accepted, so a failure in the dispatched docs.yml"
          + " run leaves release.yml green";

  @Test
  void keepsAGapWhoseEveryMatchingFindingWasDemotedOutOfTheInlineSurface() {
    // The verifier demoted the one finding the gap restates, so it is published only as a hedged
    // bullet inside the collapsed double-check block. Collapsing onto that leaves the ⚠️ section
    // asserting a mismatch that nothing below states outright (#718).
    var surfaces =
        SummarySurfaceDeduplicator.collapse(
            List.of(DISPATCH_GAP), Map.of(), List.of(demoted(DISPATCH_TITLE)));

    assertEquals(List.of(DISPATCH_GAP), surfaces.descriptionGaps());
  }

  @Test
  void collapsesThatSameGapOntoTheFindingWhenItPostsInline() {
    // Control for the test above: the pair matches, so demotion is the only thing that changed.
    var inline = finding(DISPATCH_TITLE);
    var surfaces =
        SummarySurfaceDeduplicator.collapse(List.of(DISPATCH_GAP), Map.of(), List.of(inline));

    assertEquals(List.of(), surfaces.descriptionGaps());
    // #964: the section names the finding the gap collapsed onto.
    assertEquals(List.of(inline), surfaces.gapFindings());
  }

  @Test
  void aGapThatRestatesAnEarlierGapNamesNoFinding() {
    var restated = DISPATCH_GAP + " Again.";

    var surfaces =
        SummarySurfaceDeduplicator.collapse(
            List.of(DISPATCH_GAP, restated), Map.of(), List.of(finding("Unrelated port setting")));

    assertEquals(List.of(DISPATCH_GAP), surfaces.descriptionGaps());
    assertEquals(List.of(), surfaces.gapFindings());
  }

  @Test
  void collapsesAGapThatAlsoRestatesAnInlineFindingAlongsideTheDemotedOne() {
    var surfaces =
        SummarySurfaceDeduplicator.collapse(
            List.of(DISPATCH_GAP),
            Map.of(),
            List.of(demoted(DISPATCH_TITLE), finding(DISPATCH_TITLE)));

    assertEquals(List.of(), surfaces.descriptionGaps());
  }

  @Test
  void aDemotedFindingStillTrimsAWalkthroughClauseThatRestatesIt() {
    // A demoted finding outranks a walkthrough clause even though it no longer outranks a gap: the
    // double-check bullet prints the claim's own wording and its path:line, the clause does not.
    var surfaces =
        SummarySurfaceDeduplicator.collapse(
            List.of(),
            Map.of(
                "src/A.java",
                "Added HTTP client for worker registry; returns only the first page of workers"
                    + " (pagination not walked); also adds a retry budget"),
            List.of(demoted("Worker registry pagination not followed; only first page returned")));

    assertEquals(
        "Added HTTP client for worker registry; also adds a retry budget",
        surfaces.fileSummaries().get("src/A.java"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("gapsNoFindingRestates")
  void keepsAGapNoFindingRestates(String label, String gap, String findingTitle) {
    var gaps = List.of(gap);

    var surfaces =
        SummarySurfaceDeduplicator.collapse(gaps, Map.of(), List.of(finding(findingTitle)));

    assertEquals(gaps, surfaces.descriptionGaps(), label);
  }

  static Stream<Arguments> gapsNoFindingRestates() {
    return Stream.of(
        arguments(
            "a gap that states something no finding states",
            "The PR promises a health check before dispatch, but no health field is present.",
            "Worker registry pagination not followed; only first page returned"),
        arguments(
            "a finding with no title matches nothing",
            "The PR description omits the new retry budget entirely.",
            null),
        // Identical but for the negation: "does"/"not" used to be stop words, so both sides
        // tokenized the same and the gap was deleted as a duplicate of the claim it contradicts.
        arguments(
            "a negated paraphrase contradicts the finding instead of restating it",
            "Path traversal: unvalidated client source does not reach fopen path",
            "Path traversal: unvalidated client source reaches fopen path"));
  }

  @Test
  void dropsASecondGapThatOnlyRephrasesTheFirst() {
    // No finding at all: the gaps are collapsed against each other, first bullet wins.
    var surfaces =
        SummarySurfaceDeduplicator.collapse(
            List.of(
                "RunSummary.degraded is computed from every result rather than only failures, so a"
                    + " successful tick is reported degraded.",
                "The degraded flag is computed from all results and not just failures, which"
                    + " reports a successful tick as degraded."),
            Map.of(),
            List.of());

    assertEquals(1, surfaces.descriptionGaps().size());
    assertTrue(surfaces.descriptionGaps().get(0).startsWith("RunSummary.degraded"));
  }

  @Test
  void aClaimTooShortToScoreLeavesBothCopiesStanding() {
    // Four content words on the shorter side: below MIN_OVERLAP_TOKENS, and no shared 3-word run.
    var surfaces =
        SummarySurfaceDeduplicator.collapse(
            List.of(),
            Map.of("src/A.java", "Adds the repository; query is vulnerable to SQL injection"),
            List.of(finding("SQL injection in task-name search query")));

    assertEquals(
        "Adds the repository; query is vulnerable to SQL injection",
        surfaces.fileSummaries().get("src/A.java"));
  }

  @Test
  void singleClauseWalkthroughNoteIsReturnedUntouched() {
    var note = "Added round-robin dispatch and the degraded flag computed from all results";
    var surfaces =
        SummarySurfaceDeduplicator.collapse(
            List.of(),
            Map.of("src/A.java", note),
            List.of(finding("degraded flag computed from all results, not just failures")));

    // Identity, not just equality: a note with no clause break never goes through the rebuild.
    assertSame(note, surfaces.fileSummaries().get("src/A.java"));
  }

  @Test
  void keepsANonRestatingClauseAndTheOriginalWhenNothingIsDropped() {
    var note = "Added HTTP client for the registry; linear membership lookup";
    var surfaces =
        SummarySurfaceDeduplicator.collapse(
            List.of(), Map.of("src/A.java", note), List.of(finding("Unrelated parser off-by-one")));

    assertSame(note, surfaces.fileSummaries().get("src/A.java"));
  }

  @Test
  void dropsOnlyTheRestatingClauseAndKeepsTheRest() {
    var surfaces =
        SummarySurfaceDeduplicator.collapse(
            List.of(),
            Map.of(
                "src/A.java",
                "Added HTTP client for worker registry; returns only the first page of workers"
                    + " (pagination not walked); also adds a retry budget"),
            List.of(finding("Worker registry pagination not followed; only first page returned")));

    assertEquals(
        "Added HTTP client for worker registry; also adds a retry budget",
        surfaces.fileSummaries().get("src/A.java"));
  }

  @Test
  void emptyClausesAroundASemicolonAreNotTreatedAsContent() {
    var surfaces =
        SummarySurfaceDeduplicator.collapse(
            List.of(),
            Map.of(
                "src/A.java",
                "Added HTTP client for worker registry; returns only the first page of workers"
                    + " (pagination not walked);  ;"),
            List.of(finding("Worker registry pagination not followed; only first page returned")));

    assertEquals(
        "Added HTTP client for worker registry", surfaces.fileSummaries().get("src/A.java"));
  }

  @Test
  void aWalkthroughClauseIsKeptWhenItAssertsTheOppositeOfTheFinding() {
    // The clause names strictly less than the finding does, so containment runs the other way.
    var surfaces =
        SummarySurfaceDeduplicator.collapse(
            List.of(),
            Map.of(
                "src/A.java",
                "Adds the repository; user input is sanitized before it reaches the query"),
            List.of(finding("User input is not sanitized before it reaches the SQL query")));

    assertEquals(
        "Adds the repository; user input is sanitized before it reaches the query",
        surfaces.fileSummaries().get("src/A.java"));
  }

  /**
   * ThrillhouseBot-test#299's two gaps (#1770): one says "unnotified", the other "not notified".
   */
  private static final String UNNOTIFIED =
      "Linked issue #288: \"organisers export a track's accepted talks and notify speakers\" —"
          + " decide() notifies only the first accepted proposal's speaker, leaving other speakers"
          + " of an accepted track unnotified.";

  private static final String NOT_NOTIFIED =
      "Linked issue #288: \"organisers ... notify speakers\" — decide() notifies only the first"
          + " accepted proposal's speaker, so other speakers of an accepted track are not"
          + " notified.";

  /**
   * The two #299 gaps state one claim, one with "unnotified" and one with "not notified" (#1773).
   * The first never writes "notified" and the second never writes "unnotified", so the "not" is on
   * the word the "un" stands for and the pair is listed once, whichever comes first.
   */
  @Test
  void aWordWithANegatingPrefixAndItsNegatedFormAreListedOnce() {
    assertEquals(
        List.of(UNNOTIFIED),
        SummarySurfaceDeduplicator.collapse(List.of(UNNOTIFIED, NOT_NOTIFIED), Map.of(), List.of())
            .descriptionGaps());
    assertEquals(
        List.of(NOT_NOTIFIED),
        SummarySurfaceDeduplicator.collapse(List.of(NOT_NOTIFIED, UNNOTIFIED), Map.of(), List.of())
            .descriptionGaps());
  }

  // A word with an "un" prefix is no negation: a "not" on one side and the "un" word on the other
  // never make two opposite claims one, whichever surface weighs them (#1770).
  @ParameterizedTest
  @MethodSource("oppositeClaimsHoldingBothForms")
  void aPrefixedWordNeverMakesOppositeClaimsOne(String said, String negated) {
    assertEquals(
        List.of(said, negated),
        SummarySurfaceDeduplicator.collapse(List.of(said, negated), Map.of(), List.of())
            .descriptionGaps());
    assertEquals(
        List.of(negated, said),
        SummarySurfaceDeduplicator.collapse(List.of(negated, said), Map.of(), List.of())
            .descriptionGaps());
    assertFalse(SummarySurfaceDeduplicator.titlesRestate(said, negated));
    assertFalse(SummarySurfaceDeduplicator.titlesRestate(negated, said));
    assertFalse(SummarySurfaceDeduplicator.titlesStateOneClaim(said, negated));
    assertFalse(SummarySurfaceDeduplicator.titlesStateOneClaim(negated, said));
  }

  static Stream<Arguments> oppositeClaimsHoldingBothForms() {
    return Stream.of(
        arguments(
            "The listener is unregistered when the view is registered twice",
            "The listener is not unregistered when the view is registered twice"),
        arguments(
            "The session lock is unlocked after the lock timeout expires on logout",
            "The session lock is not unlocked after the lock timeout expires on logout"),
        arguments(
            "Users are unsubscribed from the digest they subscribed to on deletion",
            "Users are not unsubscribed from the digest they subscribed to on deletion"),
        arguments(
            "Linked issue #288: the first speaker of a track is notified, other speakers stay"
                + " unnotified.",
            "Linked issue #288: the first speaker of a track is not notified, other speakers stay"
                + " unnotified."),
        // The "not" negates another place than the one the "un" word stands at.
        arguments(
            "The duplicate view is registered twice and the old listener is unregistered on close",
            "The duplicate view is not registered twice on close"),
        arguments(
            "Staff accounts are locked after five failures and guest accounts are unlocked on"
                + " logout",
            "Staff accounts are not locked after five failures on logout"),
        arguments(
            "Units are registered over HTTP and duplicates are unregistered nightly",
            "Units are not registered over HTTP nightly"),
        arguments(
            "Staff accounts are locked after logout and guest accounts are unlocked after logout",
            "Staff accounts are not locked after logout"),
        arguments(
            "Guest accounts are unlocked after logout",
            "Staff accounts are not locked and guest accounts are unlocked after logout"),
        arguments(
            "Admin sessions are locked on timeout while user sessions are unlocked on timeout",
            "Admin sessions are not locked on timeout"),
        arguments(
            "Staff accounts are locked after logout and guest accounts are unlocked after logout",
            "Staff accounts are not locked after logout and guest accounts are locked after"
                + " logout"),
        arguments(
            "The primary cache is loaded at startup and the secondary cache is unloaded at startup",
            "The primary cache is not loaded at startup"),
        arguments(
            "The view is registered twice and the view is unregistered twice on close",
            "The view is not registered twice on close"),
        arguments(
            "Expired holds are released by the nightly sweep job", "Expired holds released? No"),
        arguments(
            "The UN report is published by the press office monthly",
            "The UN report is not published by the press office monthly"),
        arguments(
            UNNOTIFIED,
            "Linked issue #288: decide() never notifies the first accepted proposal's speaker of"
                + " an accepted track."),
        // The plain side writes another inflection of the word the "un" word is built on.
        arguments(
            "The cleanup job locks staff accounts, leaving guest accounts unlocked",
            "Staff accounts are not locked by the cleanup job"),
        // The negated side writes the "un" word in another inflection than the plain side does.
        arguments(
            "Guest accounts are unlocked after logout",
            "Logout does not unlock guest accounts; guest accounts are locked after logout"),
        // The verb both sides write is the claim itself, and the "not" negates another object.
        arguments(
            "The job locks staff accounts and leaves guest accounts unlocked",
            "The job locks guest accounts but not staff accounts"),
        // Every other word lines up, but the "un" word and the "not" word are said of other nouns.
        arguments(
            "Cleanup locks accounts and leaves guest accounts unlocked",
            "Cleanup locks accounts; accounts are not locked"),
        // The "not" sits on another word than the plain word the "un" word stands for.
        arguments(
            "The gate stays unlocked while the lobby locks key",
            "The gate stays locked while the lobby locks without key"),
        // "units" starts with "un" and is no prefixed word, and "its" is no word the not negates.
        arguments("Units are registered over HTTP", "Its unit is not registered over HTTP"));
  }

  @Test
  void oppositePolarityStillCollapsesWhenTheTwoAlsoDifferInSubstance() {
    // A description gap normally quotes the PR's affirmative promise while the finding reports the
    // absence, so differing polarity alone must not keep a genuine duplicate alive.
    var surfaces =
        SummarySurfaceDeduplicator.collapse(
            List.of(
                "The PR says the worker registry is walked page by page, but the client stops"
                    + " after the first page of workers it receives."),
            Map.of(),
            List.of(finding("Worker registry pagination not followed; only first page returned")));

    assertEquals(List.of(), surfaces.descriptionGaps());
  }

  @Test
  void aContractedNegationIsDetectedSoItsOppositeSurvives() {
    // Splitting on non-alphanumeric runs tears "doesn't" into "doesn" and "t", so without the
    // contraction rewrite both gaps read as affirmative, score 1.0 on the shorter side, and the
    // negative conclusion is deleted as a restatement of the affirmative one.
    var gaps =
        List.of(
            "The registry URL is validated before use.",
            "The client doesn't validate the registry URL before use.");

    var surfaces = SummarySurfaceDeduplicator.collapse(gaps, Map.of(), List.of());

    assertEquals(gaps, surfaces.descriptionGaps());
  }

  @Test
  void aContractedNegationInTheFindingKeepsTheOpposingWalkthroughClause() {
    var surfaces =
        SummarySurfaceDeduplicator.collapse(
            List.of(),
            Map.of(
                "src/A.java",
                "Adds the repository; user input is sanitized before it reaches the SQL query"),
            List.of(finding("User input isn't sanitized before it reaches the SQL query")));

    assertEquals(
        "Adds the repository; user input is sanitized before it reaches the SQL query",
        surfaces.fileSummaries().get("src/A.java"));
  }

  @Test
  void everyContractedNegatorFormSetsPolarityAndLeavesNoStrayWord() {
    var plain = SummarySurfaceDeduplicator.claim("the value is sanitized");

    for (String contracted :
        List.of(
            "the value isn't sanitized",
            "the value isn’t sanitized",
            "the value wasn't sanitized",
            "the value won't be sanitized",
            "the value can't be sanitized",
            "the value couldn't be sanitized",
            "the value shouldn't be sanitized",
            "the value didn't sanitize")) {
      var claim = SummarySurfaceDeduplicator.claim(contracted);

      assertTrue(claim.negated(), contracted);
      assertEquals(plain.words(), claim.words(), contracted);
    }
  }

  @Test
  void negatorsSetPolarityInsteadOfBecomingContentWords() {
    var negated = SummarySurfaceDeduplicator.claim("the banlist is never refreshed");
    var plain = SummarySurfaceDeduplicator.claim("the banlist is refreshed");

    assertEquals(plain.words(), negated.words());
    assertTrue(negated.negated());
    assertFalse(plain.negated());
  }

  @Test
  void tokenizerDropsStopWordsNumbersAndSingleCharacters() {
    // "is"/"at" are stop words, "c" is a single character and "45" a line number: none of them
    // says anything about the claim, and all three match nearly every other text.
    assertEquals(
        List.of("banlist", "rea", "src", "main"),
        SummarySurfaceDeduplicator.claim("banlist is read at src/main.c:45").words());
  }

  @Test
  void inflectedFormsOfOneWordCollideAndShortWordsAreLeftAlone() {
    assertEquals(
        SummarySurfaceDeduplicator.claim("hardcoded failures return").words(),
        SummarySurfaceDeduplicator.claim("hardcodes failure returned").words());
    assertEquals(List.of("use", "log"), SummarySurfaceDeduplicator.claim("use logs").words());
  }

  /** The #41 shape: a terse title, with the wording a restatement shares sitting in the body. */
  private static Finding paginationFinding() {
    return new Finding(
        RiskLevel.HIGH,
        "collector/usage.js",
        88,
        "next_page_token is ignored after the first request",
        "list_usage sends one request and returns its items; the response's next_page_token is"
            + " never followed, so only the first page of usage records is returned.",
        null,
        null);
  }

  @Test
  void gapCollapsesOntoTheWordingInTheFindingsDescription() {
    var gap =
        "The description says the collector walks every page of usage records, but only the first"
            + " page of usage records is returned.";

    var surfaces =
        SummarySurfaceDeduplicator.collapse(List.of(gap), Map.of(), List.of(paginationFinding()));

    assertTrue(surfaces.descriptionGaps().isEmpty(), surfaces.descriptionGaps().toString());
  }

  @Test
  void gapMerelyOverlappingTheDescriptionsVocabularyIsKept() {
    // Every content word of this gap appears in the finding's description, so the overlap
    // coefficient would collapse it — but the two share no run of adjacent content words, and
    // shared vocabulary alone means little across a long description. Kept, per the bias this
    // class takes everywhere: a surviving duplicate repeats a claim, a false collapse deletes one.
    var gap = "The PR description says the response items are returned from one request.";

    var surfaces =
        SummarySurfaceDeduplicator.collapse(List.of(gap), Map.of(), List.of(paginationFinding()));

    assertEquals(List.of(gap), surfaces.descriptionGaps());
  }

  @Test
  void doubleCheckFindingRestatingAnInlineFindingNamesIt() {
    var inline = paginationFinding();
    var lowConfidence =
        new Finding(
            RiskLevel.MEDIUM,
            Confidence.LOW,
            "collector/usage.js",
            91,
            "Only the first page of usage records reaches the aggregator",
            "desc",
            null,
            null);

    assertEquals(
        Optional.of(inline), SummarySurfaceDeduplicator.restatedBy(lowConfidence, List.of(inline)));
  }

  @Test
  void doubleCheckFindingWithNothingInCommonNamesNoFinding() {
    var unrelated =
        new Finding(
            RiskLevel.LOW,
            Confidence.LOW,
            "collector/config.js",
            12,
            "Timeout is hardcoded to 30 seconds",
            "desc",
            null,
            null);

    assertEquals(
        Optional.empty(),
        SummarySurfaceDeduplicator.restatedBy(unrelated, List.of(paginationFinding())));
    // A finding with no title reduces to a claim with no words, and matches nothing.
    var titleless =
        new Finding(
            RiskLevel.LOW, Confidence.LOW, "collector/config.js", 12, null, "d", null, null);
    assertEquals(
        Optional.empty(),
        SummarySurfaceDeduplicator.restatedBy(titleless, List.of(paginationFinding())));
  }

  // #951: a bullet's title is weighed against an inline finding's description only at its own
  // location. The inline findings below are ThrillhouseBot-test's, verbatim.

  private static final Finding BED_API_TOKEN =
      new Finding(
          RiskLevel.MEDIUM,
          Confidence.HIGH,
          "java/Dockerfile",
          10,
          "BED_API_TOKEN build arg is persisted into the image and is never read by the service",
          "The final stage declares `ARG BED_API_TOKEN` (line 9) and then `ENV"
              + " BED_API_TOKEN=${BED_API_TOKEN}` (line 10). At the same time the wiring is dead: no"
              + " code in this change reads BED_API_TOKEN. Config.fromEnv has no field for it (only"
              + " BED_WARDS, BED_HOLD_TIMEOUT, BED_PAGE_SIZE and BED_DB_URL), and the token consumer"
              + " HttpDirectoryClient does not use the environment at all.",
          null,
          null);

  private static final Finding POLL =
      new Finding(
          RiskLevel.HIGH,
          Confidence.HIGH,
          "scala/src/main/scala/port/Main.scala",
          58,
          "First failed poll permanently kills the carrier-feed schedule",
          "A periodic ScheduledExecutorService task whose execution throws suppresses all"
              + " subsequent executions, so the very first carrier blip permanently stops polling"
              + " for the life of the process. After that, GET /containers/{id} and the demurrage"
              + " endpoint keep serving stale data with no error.",
          null,
          null);

  private static Finding bullet(String file, int line, String title) {
    return new Finding(RiskLevel.MEDIUM, Confidence.LOW, file, line, title, "d", null, null);
  }

  @Test
  void aBulletIsNotLinkedToAnUnrelatedFindingWhoseDescriptionMentionsItsSubject() {
    var holdTimeout =
        bullet(
            "java/docs/CONFIG-JAVA.md",
            8,
            "BED_HOLD_TIMEOUT documentation is missing its unit and its default");
    var pageSize =
        bullet(
            "java/docs/CONFIG-JAVA.md", 9, "BED_PAGE_SIZE documentation omits its default value");
    var eventsTable =
        bullet(
            "scala/src/main/scala/port/Main.scala",
            46,
            "GET /containers/{id}/events reads a table nothing in this service writes or creates");

    assertEquals(
        Optional.empty(),
        SummarySurfaceDeduplicator.restatedBy(holdTimeout, List.of(BED_API_TOKEN)));
    assertEquals(
        Optional.empty(), SummarySurfaceDeduplicator.restatedBy(pageSize, List.of(BED_API_TOKEN)));
    assertEquals(
        Optional.empty(), SummarySurfaceDeduplicator.restatedBy(eventsTable, List.of(POLL)));
  }

  @Test
  void aBulletAtTheFindingsOwnLocationIsStillWeighedAgainstItsDescription() {
    var sameLine =
        bullet(
            "scala/src/main/scala/port/Main.scala",
            56,
            "GET /containers/{id} keeps serving stale data after a failed poll");

    assertEquals(Optional.of(POLL), SummarySurfaceDeduplicator.restatedBy(sameLine, List.of(POLL)));
  }

  /** ThrillhouseBot-test#156: the double-check copy of a finding a later round posted inline. */
  @Test
  void aBulletRestatingAnInlineFindingsTitleIsLinkedAnywhere() {
    var inline =
        new Finding(
            RiskLevel.HIGH,
            Confidence.HIGH,
            "kotlin/src/main/kotlin/pod/Scheduler.kt",
            23,
            "dueEpisodes excludes an episode scheduled for exactly now, failing the in-diff test",
            "desc",
            null,
            null);
    var copy =
        bullet(
            "kotlin/src/main/kotlin/pod/Scheduler.kt",
            40,
            "Episode scheduled for exactly now is never due, failing the in-diff test");

    assertEquals(Optional.of(inline), SummarySurfaceDeduplicator.restatedBy(copy, List.of(inline)));
  }
}
