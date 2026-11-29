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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Dropping description gaps that misquote the description or cite nothing it says (#946). */
class DescriptionGapScreenTest {

  /** ThrillhouseBot-test#159's PR text, as the summary call read it. */
  private static final String RUST_159 =
      """
      Title: feat(rust): add the bookings service
      Description:
      Adds the bookings service.

      The README moves to `docs/RUST-V10.md` unchanged.
      """;

  /** The round-12 bullet: it misquotes the path and then reports its own misquote. */
  private static final String MISQUOTE =
      "PR description claims '[t]he README moves to docs/RUST-VEV10.md unchanged' — the rename is"
          + " to docs/RUST-V10.md";

  @Test
  void aGapQuotingAPassageTheDescriptionDoesNotHoldIsDropped() {
    assertEquals(List.of(), DescriptionGapScreen.screen(List.of(MISQUOTE), RUST_159, ""));
  }

  @Test
  void theSameGapQuotingTheDescriptionExactlyIsKept() {
    // The editorial bracket reads as its letter, and the backticks the description puts around the
    // path do not count against the quote.
    var exact =
        "PR description claims '[t]he README moves to docs/RUST-V10.md unchanged' — the rename is"
            + " to 'docs/RUST-V15.md'";

    assertEquals(List.of(exact), DescriptionGapScreen.screen(List.of(exact), RUST_159, ""));
  }

  @Test
  void aBracketedEndingMatchesTheWordWithAnyEnding() {
    // java #293 R2 (#1206): the body reads "following pagination to the end".
    var body =
        """
        Title: feat(java): add blood bank expiry tracker
        Description:
        - Imports each site's inventory feed, following pagination to the end.
        """;
    var gap =
        "The description says \"follow[s] pagination to the end\", but loadSlots reads the first"
            + " page and stops.";

    assertEquals(List.of(gap), DescriptionGapScreen.screen(List.of(gap), body, ""));
    assertTrue(
        DescriptionGapScreen.appearsIn(
            "importer follow[ing] pagination … to [the] end",
            DescriptionGapScreen.normalize("the importer following pagination to the end")));
    assertTrue(
        DescriptionGapScreen.appearsIn(
            "follow[s]", DescriptionGapScreen.normalize("it follows pagination")));
    assertTrue(
        DescriptionGapScreen.appearsIn(
            "follow[s]ing up", DescriptionGapScreen.normalize("following up")));
  }

  @Test
  void aBracketedEndingStillNeedsTheWordsAroundIt() {
    var body = "Description:\nImports each site's feed, following pagination to the end.";
    var misquote = "The description says \"follow[s] every link to the end\", but it stops early.";

    assertEquals(List.of(), DescriptionGapScreen.screen(List.of(misquote), body, ""));
    // The stem must open a word: "follow[s]" is not "unfollowed".
    assertFalse(
        DescriptionGapScreen.appearsIn(
            "follow[s] pagination", DescriptionGapScreen.normalize("unfollowed pagination")));
    // A short word's bracket reads as its letters: "a[n] import" is "an import", not "any".
    assertFalse(
        DescriptionGapScreen.appearsIn(
            "a[n] import of feeds", DescriptionGapScreen.normalize("any import of feeds")));
  }

  @Test
  void aQuoteGivingWhatTheChangeDoesIsNotTakenForTheDescriptionsClaim() {
    // The second quote follows the first's end, with no cue between them: it is the code's side.
    var gap =
        "The description says \"the README moves to docs/RUST-V10.md unchanged\", but the change"
            + " also rewrites it: \"bookings are capped per organizer\".";

    assertEquals(List.of(gap), DescriptionGapScreen.screen(List.of(gap), RUST_159, ""));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The description says the README moves unchanged, while the change's rename reads"
            + " 'docs/RUST-V15.md is the new home'.",
        "The description says the README moves unchanged even though the change's rename reads"
            + " 'docs/RUST-V15.md is the new home'.",
        "The description says the README moves unchanged although the rename reads"
            + " 'docs/RUST-V15.md is the new home'.",
        "The description says the README moves unchanged yet the rename reads"
            + " 'docs/RUST-V15.md is the new home'."
      })
  void aCueInAnEarlierClauseDoesNotAttributeTheQuote(String gap) {
    assertEquals(List.of(gap), DescriptionGapScreen.screen(List.of(gap), RUST_159, ""));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The description never mentions 'the Redis cache layer', which the change adds.",
        "The description does not state 'the Redis cache layer' anywhere.",
        "The description doesn't say 'the Redis cache layer' is added.",
        "The description fails to mention 'the Redis cache layer'.",
        "The description leaves out 'the Redis cache layer' entirely.",
        "The description omits 'the Redis cache layer'.",
        "Not mentioned in the description: 'the Redis cache layer'.",
        "Nothing in the description covers 'the Redis cache layer'.",
        "The PR body does not say 'the Redis cache layer' anywhere.",
        "The PR says nothing about 'the Redis cache layer'."
      })
  void aQuoteTheDescriptionIsSaidToLackIsNotTakenForItsClaim(String gap) {
    assertEquals(List.of(gap), DescriptionGapScreen.screen(List.of(gap), RUST_159, ""));
  }

  @Test
  void aNegationAboutTheCodeDoesNotUnsayWhatTheDescriptionIsSaidToSay() {
    // The negation sits before the cue, and the verb introduces the quote: the quote is the
    // description's claim, so a misquote of it is dropped.
    var gap =
        "The code doesn't do what the description says: 'emails are sent the instant an episode"
            + " goes live'.";

    assertEquals(List.of(), DescriptionGapScreen.screen(List.of(gap), RUST_159, ""));
  }

  @Test
  void aLongRunBetweenTheCueAndTheQuoteKeepsTheCue() {
    var gap =
        "The description states as its relocation guarantee that subscribers keep the old"
            + " documentation path only until the rename lands with content unchanged and the"
            + " quote reads 'the README moves to docs/RUST-VEV10.md unchanged'.";

    assertEquals(List.of(), DescriptionGapScreen.screen(List.of(gap), RUST_159, ""));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The PR's description reads 'the README moves to docs/RUST-V8.md'.",
        "The pull request states 'the README moves to docs/RUST-V8.md'.",
        "The PR title says 'the README moves to docs/RUST-V8.md'.",
        "The PR body claims that 'the README moves to docs/RUST-V8.md'.",
        "The author promises 'the README moves to docs/RUST-V8.md'."
      })
  void everyCueAttributesTheQuoteToTheDescription(String gap) {
    assertEquals(List.of(), DescriptionGapScreen.screen(List.of(gap), RUST_159, ""));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The page's <title> element reads 'Bookings dashboard home' on every route.",
        "The response body reads 'retry after thirty seconds' on a conflict.",
        "The author's code caps caching at 'CACHE_TTL_SECONDS', but the description promises"
            + " unbounded caching.",
        "The description column renders raw markup ('<b>bold</b>') on every card."
      })
  void aBareTitleBodyAuthorOrDescriptionDoesNotAttributeAQuote(String gap) {
    assertFalse(DescriptionGapScreen.misquotes(gap, DescriptionGapScreen.normalize(RUST_159)));
  }

  @Test
  void anElidedSubjectStillAttributesTheQuote() {
    var gap = "Claims 'the README moves to docs/RUST-V8.md' while the rename is elsewhere.";

    assertEquals(List.of(), DescriptionGapScreen.screen(List.of(gap), RUST_159, ""));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The description states: 'the README moves to docs/RUST-V8.md'.",
        "The description states, 'the README moves to docs/RUST-V8.md'.",
        "The description says that, 'the README moves to docs/RUST-V8.md'."
      })
  void aColonOrCommaAfterTheVerbKeepsTheCueWithItsQuote(String gap) {
    assertEquals(List.of(), DescriptionGapScreen.screen(List.of(gap), RUST_159, ""));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The description states the path, the code reads 'docs/RUST-V15.md is the new home'.",
        "The description names the moved README, 'docs/RUST-V15.md is the new home' is the"
            + " rename's own line."
      })
  void aCommaThatDoesNotFollowTheVerbStillBreaksTheClause(String gap) {
    assertEquals(List.of(gap), DescriptionGapScreen.screen(List.of(gap), RUST_159, ""));
  }

  @Test
  void anOmissionPartMayReQuoteTheEndOfThePartBeforeIt() {
    var source = DescriptionGapScreen.normalize("The cache is bounded by TTL.");

    assertTrue(DescriptionGapScreen.appearsIn("The cache is bounded … bounded by TTL", source));
    assertFalse(DescriptionGapScreen.appearsIn("bounded by TTL … the cache", source));
  }

  @Test
  void curlyQuotesAndCaseAreFoldedBeforeTheQuoteIsLookedUp() {
    var kept = "The PR description states “THE README MOVES TO docs/RUST-V10.md”.";
    var dropped = "The PR description states ‘the README moves to docs/RUST-V8.md’.";

    assertEquals(List.of(kept), DescriptionGapScreen.screen(List.of(kept, dropped), RUST_159, ""));
  }

  @Test
  void anOmissionSplitsTheQuoteIntoPartsThatMustAppearInOrder() {
    var elided = "The description says 'Adds the bookings … moves to docs/RUST-V10.md'.";
    var bracketed = "The description says '[the service] moves to docs/RUST-V10.md'.";
    var reordered = "The description says 'docs/RUST-V10.md … Adds the bookings'.";

    assertEquals(
        List.of(elided, bracketed),
        DescriptionGapScreen.screen(List.of(elided, bracketed, reordered), RUST_159, ""));
  }

  @Test
  void aSingleQuotedWordIsNotJudged() {
    var gap = "The description says the store is 'persistent', but it is an in-memory map.";

    assertEquals(List.of(gap), DescriptionGapScreen.screen(List.of(gap), RUST_159, ""));
  }

  @Test
  void aQuoteFromTheLinkedIssueIsNotAMisquote() {
    var linked =
        """
        Issues this pull request is linked to: #117

        ### Issue #117: Podcast scheduler
        - [ ] Scheduling an episode whose publish time is in the past is rejected
        """;
    var gap =
        "Linked issue #117: the issue's title says 'scheduling an episode whose publish time is in"
            + " the past is rejected' — no validation rejects it.";

    assertEquals(List.of(gap), DescriptionGapScreen.screen(List.of(gap), RUST_159, linked));
  }

  @Test
  void withNoPrTextNothingIsJudgedAMisquote() {
    assertEquals(List.of(MISQUOTE), DescriptionGapScreen.screen(List.of(MISQUOTE), "", ""));
    assertEquals(List.of(MISQUOTE), DescriptionGapScreen.screen(List.of(MISQUOTE), null, ""));
  }

  @Test
  void anApostropheNeitherOpensNorClosesAQuote() {
    var gap = "The PR's description doesn't mention the author's retry budget at all.";

    assertFalse(DescriptionGapScreen.misquotes(gap, DescriptionGapScreen.normalize(RUST_159)));
  }

  @Test
  void aDocsVersusCodeMismatchIsNotADescriptionGap() {
    // scala #176: the PR description never mentions TRACKED_PORTS.
    var docs =
        "The configuration doc's TRACKED_PORTS example uses a space separator while the parser"
            + " splits on commas.";

    assertEquals(List.of(), DescriptionGapScreen.screen(List.of(docs), RUST_159, ""));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The description promises retries with backoff; no retry loop exists.",
        "Linked issue #113: at most 8 open listings — not implemented.",
        "Claims structured JSON audit logging, but the release handler logs plain text.",
        "States that results are cached, but nothing caches them.",
        "Not mentioned: the change also adds a CI workflow and a Dockerfile.",
        "The stated five-minute cache is not implemented.",
        "Scope is narrower than the change: only the scheduler is covered.",
        "The PR body says the cache is bounded; it is not.",
        "The pull request's title names only the scheduler; the change also adds a CLI.",
        "The PR says it adds retries; no retry loop exists.",
        "Acceptance criteria require rejecting past dates; nothing does.",
        "The Dockerfile the change adds is never mentioned.",
        "Unmentioned: the change also adds a CI workflow.",
        "Says the cache is bounded; it is not.",
        "The author caps the retry budget at three attempts; the change has no cap."
      })
  void aGapCitingTheDescriptionOrALinkedIssueIsKept(String gap) {
    assertTrue(DescriptionGapScreen.cites(gap), gap);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The configuration doc's comment mentions TRACKED_PORTS with a space separator while the"
            + " parser splits on commas.",
        "The page <title> is set after the content loads, so the tab reads blank at first.",
        "The response body is parsed as JSON even when the content type is text."
      })
  void aGapNamingNeitherTheDescriptionNorAnIssueIsNotCiting(String gap) {
    // A bare "mentions", "title" or "body" names the change's own documents or payloads.
    assertFalse(DescriptionGapScreen.cites(gap), gap);
  }

  @Test
  void anUnchangedListIsReturnedAsItIs() {
    var gaps = List.of("The description promises retries; none exist.");

    assertSame(gaps, DescriptionGapScreen.screen(gaps, RUST_159, ""));
  }

  /** A description whose retry behaviour a run-together quote can misstate (#1064). */
  private static final String RETRIES =
      """
      Title: feat: retry the registry call
      Description:
      Retries three times on failure. Set `retryBudget` to change it.
      """;

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The description promises 'retriesforever', but the code stops after three.",
        "The description states 'retryForever'; the loop is bounded.",
        "The description says 'retryBudgetForever' is the setting."
      })
  void aRunTogetherOrCamelCasedMisquoteIsDropped(String gap) {
    assertEquals(List.of(), DescriptionGapScreen.screen(List.of(gap), RETRIES, ""));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The description promises 'retriesthree', but the code retries twice.",
        "The description says 'retryBudget' defaults to three; nothing reads it.",
        "The description says 'retrybudget' is configurable; nothing reads it.",
        // The quote spaces out the identifier the description runs together.
        "The description says 'retry budget' defaults to three; nothing reads it."
      })
  void aRunTogetherQuoteThePrTextHoldsIsKept(String gap) {
    assertEquals(List.of(gap), DescriptionGapScreen.screen(List.of(gap), RETRIES, ""));
  }

  @Test
  void aPossessiveInThePrTextStillHoldsTheQuotedIdentifier() {
    var source = DescriptionGapScreen.normalize("Raise `retryBudget`'s default to five.");

    assertFalse(
        DescriptionGapScreen.misquotes("The description says 'retryBudget' is raised.", source));
  }

  @Test
  void anOrdinaryWordIsNotTakenForTwoRunTogether() {
    var source = DescriptionGapScreen.normalize("the theory of retries");

    assertFalse(DescriptionGapScreen.runTogether("theory", source));
    assertFalse(DescriptionGapScreen.runTogether("retriesx", source));
    assertTrue(DescriptionGapScreen.runTogether("retriesforever", source));
    assertTrue(DescriptionGapScreen.runTogether("foreverretries", source));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "'retries forever' is what the description promises; the code retries three times.",
        "The code retries three times; 'retries forever' is what the PR says.",
        "'the README moves to docs/RUST-V8.md' was what the PR body claims.",
        // Past-tense attributions, after the quote and before it.
        "'retries forever' was what the description stated.",
        "'retries forever' was what the PR promised.",
        "The description claimed 'retries forever', but the loop is bounded."
      })
  void aMisquoteAttributedAfterTheQuoteIsDropped(String gap) {
    assertEquals(List.of(), DescriptionGapScreen.screen(List.of(gap), RUST_159, ""));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "'retries forever' is what the code does, not what the description says.",
        "'retries forever' is not what the description says; it is the code's own default.",
        "'retries forever' is what the description never says.",
        "'retries forever' is what the description says the code does not do.",
        "'the README moves to docs/RUST-V10.md unchanged' is what the description says, and it"
            + " does not."
      })
  void aQuoteTheTrailingClauseDoesNotAttributeOrThatHoldsIsKept(String gap) {
    assertEquals(List.of(gap), DescriptionGapScreen.screen(List.of(gap), RUST_159, ""));
  }

  @Test
  void anOmissionIsCoveredOnlyWhenTheDescriptionNowHoldsTheQuotedPassage() {
    var source = DescriptionGapScreen.normalize(RUST_159);

    assertTrue(
        DescriptionGapScreen.omissionCovered(
            "The description never mentions 'the bookings service'.", source));
    assertTrue(
        DescriptionGapScreen.omissionCovered(
            "The PR says nothing about 'the bookings service'.", source));
    assertTrue(
        DescriptionGapScreen.omissionCovered(
            "The description never mentions \"the bookings service\".", source));
    assertFalse(
        DescriptionGapScreen.omissionCovered(
            "The description never mentions 'the Redis cache layer'.", source));
    // The code's side, and a claim rather than an omission, are not omissions of the description.
    assertFalse(
        DescriptionGapScreen.omissionCovered(
            "The code never calls 'the bookings service'.", source));
    assertFalse(
        DescriptionGapScreen.omissionCovered(
            "The description says 'the bookings service' is new.", source));
    assertFalse(
        DescriptionGapScreen.omissionCovered("The description never mentions 'bookings'.", source));
  }

  @ParameterizedTest
  @ValueSource(strings = {"The server's URL is hardcoded.", "The server’s URL is hardcoded."})
  void aPossessiveBetweenCompoundIdentifierWordsStillHoldsTheClaim(String description) {
    var gap = "The description says 'serverUrl' is hardcoded, but the server URL is configurable.";
    assertEquals(List.of(gap), DescriptionGapScreen.screen(List.of(gap), description, ""));
    assertEquals(
        List.of(),
        DescriptionGapScreen.screen(
            List.of("The description says 'serverTimeout' is hardcoded, but it is configurable."),
            description,
            ""));
    assertFalse(DescriptionGapScreen.misquotes(gap, DescriptionGapScreen.normalize(description)));
  }

  /** #1134's bullet: the description disclosed what it did not do. */
  static final String DISCLOSED_1134 =
      "The description says the live eval was not run, so effectiveness of the new checks beyond"
          + " unit tests is unconfirmed (disclosed, not contradicted).";

  /** #1142's bullet: it says the change matches the diff and there is no gap. */
  static final String NO_GAP_1142 =
      "The description says the issue's third acceptance criterion, measuring on a corpus round"
          + " with #1078 enabled, is unmet; the change only states the deterministic check, which"
          + " matches the diff — no gap beyond the noted scope";

  /** #1141's bullet: an unmet criterion of linked issue #952, though it matches the description. */
  static final String LINKED_1141 =
      "Linked issue #952: The IaC scan drops a model finding on the same line and same rule — the"
          + " description instead adds a suggestion-based merge (removesDetectedLine); the change"
          + " matches the description but is broader or different than this criterion as written.";

  @ParameterizedTest
  @ValueSource(
      strings = {
        DISCLOSED_1134,
        NO_GAP_1142,
        "The description says retries are capped; `Client.java` caps them, so there is no mismatch.",
        "The description says the cache is bounded, which is consistent with the description.",
        // A closing "(disclosed)" is the bullet's verdict on what the description says.
        "The description says the live eval was not run (disclosed).",
        "The description says the live eval was not run (disclosed; not contradicted)",
        // Plurals, an adverb before "disclosed", and a closing "(not contradicted)".
        "The description covers it; there are no gaps between the description and the change.",
        "The description says the export is atomic; the change has no discrepancies.",
        "The description says the live eval was not run (already disclosed).",
        "The description says the eval was untested (not contradicted).",
        // A concession noun ending its phrase before a preposition.
        "The description says retries are capped; there is no gap between it and `Client.java`.",
        // Only "no gap" can modify a noun; the other shapes take any word after them.
        "The description says retries are capped; the change matches the diff exactly."
      })
  void aBulletConcedingThereIsNoMismatchIsRecognised(String gap) {
    assertTrue(DescriptionGapScreen.concedesNoGap(gap));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        LINKED_1141,
        "Linked issue #952: The check-run title reports the open total — no changed file touches"
            + " check-run title construction, and the description does not claim it here.",
        "The description says the README moves unchanged; `docs/RUST-V10.md` rewrites it.",
        // The concession is the description's own words, quoted.
        "The description says \"no gap remains in the retry logic\", but `Client.java` retries"
            + " forever.",
        // The concession is the claim the description is said to make, paraphrased.
        "The description says no gap remains in the retry logic, but `Client.java` retries"
            + " forever.",
        "The description says the config table matches the diff; `Config.java` adds a new key.",
        "The description says every limit is disclosed; `README.md` omits the burst limit.",
        // A negated concession states the mismatch.
        "The description says retries are capped; `Client.java` is not consistent with the"
            + " description.",
        "The description says the cap is 8; the change never matches the description.",
        "The description says retries are capped; `Client.java` isn't consistent with the"
            + " description.",
        "The description says the cap is 8; the change is not at all consistent with the"
            + " description.",
        "The description says the cap is 8; the change doesn't really match the description.",
        // "Disclosed" outside a closing parenthesis, or negated inside one, is no verdict.
        "The description says the eval ran; the skipped eval is disclosed (in the CHANGELOG only)"
            + " and `ci.yml` drops it.",
        "The description says the export is atomic; the rename is (not disclosed).",
        "The description says the eval ran; `ci.yml` drops the eval skipped last round (disclosed"
            + " in the CHANGELOG only).",
        "The description says the eval ran; `ci.yml` drops it (disclosed by a follow-up comment).",
        "The description says the cap is 8; the change cannot be consistent with the description.",
        "The description says the cap is 8; the change no longer matches the description.",
        "The description says the cap is 8; the change fails to match the description.",
        "The description says the export is atomic; the rename is not disclosed.",
        // A concession the bullet goes on past states a gap after it.
        "The description says the parser is unchanged; there is no mismatch in the parser, but"
            + " `Cache.java` drops entries.",
        // The description as the one disclosing.
        "The description disclosed the burst limit; `README.md` omits it.",
        // An exception after the concession states the gap.
        "The description covers the retry cap; the change matches the description except that it"
            + " omits the timeout key.",
        "The description covers the retry cap; the change matches the description though"
            + " `Client.java` omits the timeout key.",
        "The description covers the retry cap; the change matches the description unless the"
            + " timeout key is set.",
        // "No gap" modifying a noun after it is no verdict.
        "The description says the retry path is covered; `Client.java` has no gap handling for the"
            + " timeout case.",
        "The description says the retry path is covered; `Client.java` has no gap-handling code.",
        "The description says the export is atomic; it runs no mismatch analysis.",
        // An exception before the concession, or one with no clause break before it.
        "Other than the timeout key, the change matches the description.",
        "Except for the timeout key, the change matches the description.",
        "Aside from the timeout key, the change matches the description.",
        "The change matches the description excluding the timeout key.",
        // "Otherwise" says there is an exception to the concession.
        "The change omits the timeout key and otherwise matches the description.",
        "The change matches the description for the rest but drops the cap."
      })
  void aStatedGapOrAnUnmetLinkedIssueCriterionIsNotAConcession(String gap) {
    assertFalse(DescriptionGapScreen.concedesNoGap(gap));
  }

  /** The #1124 Description vs. Implementation bullet (summary comment 6200091800). */
  static final String SPECULATIVE_1124 =
      "The description says \"Every MUST is Met or N/A\" with the Unmet ones all SHOULD or"
          + " SUGGESTED; a review pass flags that crypto_used_network and version_tags_signed may"
          + " be silver-MUST criteria, in which case the .bestpractices.json answers (Unmet) would"
          + " be rejected by the bestpractices.dev save step the post-merge checklist describes.";

  /** What #1124's description said, as the summary call read it. */
  static final String PR_1124 =
      """
      Title: docs: prepare for the OpenSSF Best Practices silver level
      Description:
      `.bestpractices.json`: proposed status and justification for all 55 silver criteria.
      Every MUST is Met or N/A. The Unmet ones are SHOULD or SUGGESTED.
      Criteria that already have an answer may need editing by hand.
      """;

  @Test
  void theSpeculativeEntryOf1124IsAGuess() {
    assertTrue(DescriptionGapScreen.speculative(SPECULATIVE_1124, PR_1124));
    assertTrue(DescriptionGapScreen.creditsReview(SPECULATIVE_1124));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The description says retries are capped, but the cap might never apply.",
        "The description says the cache is bounded; the TTL could be ignored by `Cache.java`.",
        "The description says the export is stable; the format may not be what clients parse.",
        "Linked issue #113: at most 8 listings per seller — the cap may be enforced elsewhere.",
        // A hedge ending the bullet.
        "The description says the cap is enforced, and it might.",
        // A condition is a guess even after a consequence word.
        "The description says the cap holds, so the save is rejected in which case it fails.",
        // A consequence word after no stated mismatch does not make the guess a gap.
        "The description says the API is stable, so clients might break.",
        // Modal verbs over another verb, contracted, and the hedging adverbs.
        "The description says retries are capped, but the cap may expire.",
        "The description says the DCO check runs on every push; the workflow could skip forks.",
        "The description says the limit holds; it couldn't be enforced on a retry.",
        "The description says the limit holds; it couldn’t be enforced on a retry.",
        "The description says the export is atomic; it is possibly written in place.",
        "The description says the cap holds; maybe the next retry drops it.",
        "The description says the cache is bounded; it is likely unbounded.",
        "The description says the export is atomic; the rename probably happens late.",
        "The description says the token is checked; it is potentially reused.",
        "The description says the queue drains; it seemingly stalls.",
        // A hedge opening its sentence, the capitalised modal verb included.
        "The description says the export is atomic. Perhaps the rename is skipped.",
        "The description says the export is atomic. May be written in place."
      })
  void aHedgeInTheBulletsOwnWordsIsAGuess(String gap) {
    assertTrue(DescriptionGapScreen.speculative(gap, RUST_159));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        // A definite, diff-backed gap.
        "The description says the README moves unchanged; `docs/RUST-V10.md` rewrites it.",
        // A definite gap weighing what it causes.
        "The description says retries are capped; `Client.java` retries forever, so callers"
            + " might hang. Queue.java is unbounded, which means data may be dropped.",
        // The hedge is the description's own, quoted.
        "The description says \"tokens may be reused once\", but `Auth.java` rejects a reuse.",
        // The month is not the modal verb.
        "The description says the release is cut in May, but `release.yml` hard-codes June.",
        "The description says the cut-off moved. May 3 is still in `release.yml`.",
        // A symbol a code span names is not a hedge, nor is a hyphenated name.
        "The description says the `may-retry` flag is respected, but `Client.java` ignores it.",
        "The description says the may-retry flag is respected, but Client.java ignores it.",
        "The description says perhaps-tagged files ship; the release-could list drops them.",
        // The hedge is the issue's criterion, not the bullet's evidence.
        "Linked issue #113: the cache may be bypassed with a header — no changed file reads one.",
        // Nothing follows a dash, so the whole text is the criterion.
        "Linked issue #113: listings might expire past a TTL",
        // "Mighty" is not a hedge, nor is the hyphenated name "maybe-tagged".
        "The description says the mighty README moves; maybe-tagged files are left out."
      })
  void aStatedGapIsNotAGuess(String gap) {
    assertFalse(DescriptionGapScreen.speculative(gap, RUST_159));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The description promises failed uploads leave no file; with Upload.java writing before validation, an invalid request would leave a partial file.",
        "The description promises at most two attempts; Client.java calls the provider a third time, which would exceed that limit."
      })
  void wouldCanStateAConcreteCounterfactual(String gap) {
    assertFalse(DescriptionGapScreen.speculative(gap, RUST_159));
  }

  @Test
  void aHedgeTheDescriptionItselfMakesIsNotTheBulletsGuess() {
    var paraphrased =
        "The description says answers that may be stale are edited, but none are listed.";
    var source = PR_1124 + "Answers that may be stale are kept.";

    assertFalse(DescriptionGapScreen.speculative(paraphrased, source));
    assertTrue(DescriptionGapScreen.speculative(paraphrased, PR_1124));
    // Punctuation around the hedge does not break its context: normalising strips it.
    assertFalse(
        DescriptionGapScreen.speculative(
            "The description says answers may, however, be edited by hand, but none are.",
            "Answers may, however, be edited by hand."));
    // A hedge with no word after it paraphrases nothing, whatever the source holds.
    assertTrue(
        DescriptionGapScreen.speculative(
            "The description says the cache is bounded, and the bound may be.", source));
    // The same hedge and verb about another subject is the bullet's own guess.
    assertTrue(
        DescriptionGapScreen.speculative(
            "The description says the cache is bounded; the retry loop might collapse the pool.",
            "The rate limiter might collapse under sustained load."));
    // A bullet with no full stop is one sentence.
    assertFalse(
        DescriptionGapScreen.speculative(
            "The description says answers that may be stale are edited, but none are", source));
    // A hedge ending its sentence takes no context from the next one.
    assertTrue(
        DescriptionGapScreen.speculative(
            "The description says the cap holds, and the bound might. Be checked against it.",
            "The bound might be checked against the source in the old format."));
    // A sentence the source wraps across lines is still one sentence; list items are not.
    assertFalse(
        DescriptionGapScreen.speculative(
            "The description says answers that may be stale are kept verbatim, but no file does.",
            "Answers that may\nbe stale are kept."));
    assertTrue(
        DescriptionGapScreen.speculative(
            "The description says answers that may be stale are kept verbatim, but no file does.",
            "- Answers that may\n- be stale entries are dropped"));
    assertTrue(
        DescriptionGapScreen.speculative(
            "The description says answers that may be stale are kept verbatim, but no file does.",
            "Answers that may\n  \nbe stale entries are dropped"));
    // A CRLF blank line splits the same way.
    assertTrue(
        DescriptionGapScreen.speculative(
            "The description says answers that may be stale are kept verbatim, but no file does.",
            "Answers that may\r\n\r\nbe stale entries are dropped"));
    // A hedge's context is read within one sentence of the source.
    assertTrue(
        DescriptionGapScreen.speculative(
            "The description says entries that may be stale are dropped, but none are.",
            "Old answers that may. Be stale entries are dropped."));
  }

  /**
   * #1150's last Description vs. Implementation entry, crediting a finding fixed on an earlier head
   * (summary of the final approving review).
   */
  static final String CREDITED_1150 =
      "The description says \"Counts-only, salvaged and carried summaries are not checked\", but"
          + " the FindingPipeline finding shows carried PriorOverviewCarryover text is verified,"
          + " contradicting the stated claim.";

  /**
   * Corpus round 19's round-2 linked-issue gaps saying no finding shows the criterion met (#1203),
   * java ThrillhouseBot-test#293, scala #297 and c #302.
   */
  static final String NEGATED_293 =
      "Linked issue #291: registration rejects any unit whose expiry is more than 42 days after its"
          + " collection time with HTTP 422 — no changed file or finding shows such a rejection or"
          + " a 422 response.";

  static final String NEGATED_297 =
      "Linked issue #283: '`POST /readings` rejects batches larger than 500 readings with HTTP 413'"
          + " — no changed file or finding shows any batch-size limit or 413 handling";

  static final String NEGATED_302 =
      "Linked issue #282: 'Locks a dock for 10 minutes after 3 consecutive failed code entries' —"
          + " no changed file or finding shows any failed-entry counting or dock lockout …";

  @ParameterizedTest
  @ValueSource(
      strings = {
        "A review pass flags that the DCO check skips merge commits.",
        "The earlier review noted the workflow is unpinned.",
        "The description says the job is pinned, as flagged by the review.",
        "One finding reports the description's claim is wrong.",
        "One finding raises the DCO question; nothing in the diff adds a sign-off.",
        "A finding found that `dco.yml` skips merges.",
        "The review says the description overstates the cap.",
        "The description says every commit is signed; the gap was found by the review.",
        "The description says X; the reviewer found `dco.yml` does Y.",
        // An auxiliary between the review and its verb, and passives with any preposition.
        "The earlier review had flagged the workflow is unpinned.",
        "One finding has reported the description's claim is wrong.",
        "The description says every commit is signed; the gap was reported during the review.",
        "The description says every commit is signed; it was flagged by one of the reviewers.",
        // A later credit in the clause counts when the first is the description's.
        "The description says one reviewer reported it without the earlier review flagging it.",
        // A finding or review named with a qualifier, and verbs that show or indicate.
        CREDITED_1150,
        "The description says the cap holds; an earlier finding indicates `Cap.java` ignores it.",
        "The description says the cap holds; the review's finding points out the cap is unused.",
        "The description says the cap holds; the CapCheck finding revealed it is never read.",
        "The description says the cap holds; it is shown by the earlier review to be unused.",
        // A "by" that is not the verb's agent does not move the subject.
        "The description says the cap holds; the finding shows it is set by the loader.",
        // A negation in another clause, or one bound to another noun, leaves the credit (#1203).
        "The description says the job never retries; the review flagged that it does.",
        "The job never retries as the review flagged, though the description says it does.",
        "The description says the job never retries and reviewers flagged that it does.",
        "The description says retries are capped; not capped retries loop until reviewers flagged"
            + " them.",
        "The description says the T-shaped cap holds; the reviewer flagged it unused.",
        // A negation after the crediting verb negates what the review reported, not the credit.
        "The description says the job retries; the review flagged that it never retries.",
        "The description says the cap is read; the finding shows it is not read.",
        // A negation too far before a verb to bind it, with the review noun after the verb.
        "The description says retries are capped; not capped retries loop forever as flagged by"
            + " the reviewer.",
        "The description says retries are capped; not capped retries loop forever as shown by the"
            + " review."
      })
  void aBulletCreditingTheReviewIsRecognised(String gap) {
    assertTrue(DescriptionGapScreen.creditsReview(gap));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The description says the README moves unchanged; `docs/RUST-V10.md` rewrites it.",
        "The description promises a review step for releases, but no workflow runs one.",
        "The description says findings are posted inline, but `Publisher.java` lists them.",
        // The credit is the description's own words: stated, or quoted.
        "The description says one reviewer reported downtime; `health.sh` reports healthy.",
        "The description says \"a review pass flags every commit\", but `dco.yml` skips merges.",
        "The checklist is done, but `a review pass flags every commit` is not backed here.",
        "The description says one finding reports downtime; `health.sh` passes.",
        "The description says the job was flagged by the review, but `ci.yml` passes.",
        // The criterion of a linked-issue gap is the issue's words.
        "Linked issue #113: a reviewer flags every listing over the cap — no changed file does.",
        // A reviewer named without a verb crediting the claim.
        "The description says a review step gates releases, but no workflow runs one.",
        // A crediting stem used as a noun.
        "The description says findings are posted inline, `Publisher.java` shows a report the"
            + " review filters out.",
        "The description says alerts fire; `Alerts.java` drops every warning the reviewers see.",
        // A review noun with no crediting verb near it.
        "The description says the job is pinned; no workflow runs a review step.",
        "The release notes are long; the description never mentions where review happens.",
        // Words that only start like a crediting verb or a review noun.
        "The description says the review notebook pointer is spotless; `Doc.java` drops it.",
        "The description says reviewed sayings are kept; `Log.java` drops them.",
        // A verb that shows, with no review noun near it, or in the description's own clause.
        "The description says the cap holds; the diff shows `Cap.java` ignores it.",
        "The description says the cap holds; `Cap.java` shows the value the review reads.",
        "The description says the cap holds; the show the review lists is `Cap.java`.",
        // A review noun too far from the verb to be its subject or agent.
        "The description says the cap holds; the review of the old and slow loader path now shows"
            + " it unused.",
        "The description says the cap holds; it is shown by one of the many slow nightly reviews.",
        "The description says the review shows every commit; `ci.yml` skips merges.",
        "The description says \"the FindingPipeline finding shows the text\", but none does.",
        // A review noun under a negation says the review did not state it (#1203).
        NEGATED_293,
        NEGATED_297,
        NEGATED_302,
        "The description says retries are capped; neither the diff nor any finding shows a cap.",
        "The description says retries are capped; no finding reports a cap.",
        "The description says the job is pinned; the unpinned action is not flagged by any finding.",
        "The description says the job is pinned; the unpinned action wasn't flagged by any reviewer.",
        "The description says the cap holds; it was never reported by any reviewer.",
        // A negation between the review noun and its crediting verb.
        "The description says the job is pinned; the review did not flag the unpinned action.",
        "The description says retries are capped; reviewers didn't report a cap.",
        "The description says retries are capped; the review has never flagged a cap.",
        "The description says the cap holds; no reviewer has flagged it.",
        "The description says the cap holds; the finding never mentions it.",
        "The description says the cap holds; the earlier finding does not show it unused.",
        // A negated verb with the review noun after it, past a determiner.
        "The description says the job is pinned; the unpinned action wasn't flagged by the"
            + " reviewer.",
        "The description says the cap holds; the overflow was not reported during the review.",
        "The description says the cap holds; it is not shown by the earlier review to be unused."
      })
  void aBulletNotCreditingTheReviewIsNotRecognised(String gap) {
    assertFalse(DescriptionGapScreen.creditsReview(gap));
  }

  /** #1147's entry (summary comment 6215068789): it says the material cannot confirm a claim. */
  static final String UNCONFIRMED_1147 =
      "The description links acceptance criteria from issue #1146 (\"Tests from the #1134 and"
          + " #1142 bullets: dropped\", \"Test from the #1141 bullet: kept\"); tests for exactly"
          + " these cases are described and the changed-file list shows additions to"
          + " DescriptionGapScreenTest and DescriptionGapCarryoverTest, but the material alone cannot"
          + " confirm each assertion holds as claimed — these criteria appear addressed rather than"
          + " disproven, so no firm unmet criterion is asserted beyond this note's uncertainty.";

  /** #1137's entry (summary comment 6209544027). */
  static final String UNCONFIRMED_1137 =
      "The description says the task-list mark is dropped and the '(N more not shown)' line is not"
          + " a criterion; the changed-file list and findings cannot confirm this parsing behavior.";

  @ParameterizedTest
  @ValueSource(
      strings = {
        UNCONFIRMED_1147,
        UNCONFIRMED_1137,
        "The description says the cache is bounded; this is not independently verifiable.",
        "The description says retries are capped; the criteria appear to be addressed.",
        "The description says retries are capped; the material can't verify it.",
        // A trailing clause break leaves the last clause with words as the verdict.
        "The description says retries are capped; the material cannot confirm it; ",
        // An abbreviation is not a file name.
        "The corpus-round criterion, e.g. the run with #1078 enabled, cannot be confirmed from the"
            + " material.",
        "The corpus-round criterion, i.e. the run with #1078 enabled, cannot be confirmed.",
        // What the material cannot confirm is not a mismatch the bullet states.
        "The description says the key is kept; the material cannot confirm the key is omitted.",
        // A passive "verified" is read as well as "verify".
        "The description says retries are capped; the cap cannot be verified from the material."
      })
  void aBulletThatOnlySaysItCannotConfirmAssertsNothing(String gap) {
    assertTrue(DescriptionGapScreen.assertsNothing(gap));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        // A definite gap naming the code, even with an unconfirmed part.
        "The description says retries are capped; `Client.java` retries forever, which the tests"
            + " cannot confirm.",
        "The description says retries are capped; the tests cannot confirm the cap, and"
            + " Client.java retries forever.",
        // A stated mismatch in the last clause.
        "The description says the cap cannot be verified; the change hard-codes it to 8.",
        // An unmet criterion of a linked issue.
        "Linked issue #952: The IaC scan drops a model finding on the same line — the change cannot"
            + " confirm it.",
        // The non-assertion is the description's own words, quoted.
        "The description says \"the cap cannot be verified\", but the change adds a check.",
        "The description says the README moves unchanged; `docs/RUST-V10.md` rewrites it.",
        // Nothing but clause breaks.
        "; , —",
        // A mismatch stated in an earlier clause of the bullet's own.
        "The change sets the cap to 16, not the described 8; the tests cannot confirm it because"
            + " they skip the path.",
        "The change omits the timeout key, and the material cannot confirm the rest.",
        "The change dropped the timeout key; the material cannot confirm why.",
        // A mismatch before the non-assertion in the same clause.
        "The change omits the timeout key which the material cannot confirm.",
        // The description's claim, then the bullet's own mismatch past a contrast.
        "The description says the cap holds but the change drops it; the material cannot confirm"
            + " why.",
        // The non-assertion is the description's claim, as the bullet reports it.
        "The cap is unmet; the description says the criteria cannot be verified.",
        "The description says the criteria cannot be verified.",
        // "Not verified" states what the change lacks.
        "The description says retries are tested; the cap is not verified by any test."
      })
  void aBulletStatingAMismatchAssertsSomething(String gap) {
    assertFalse(DescriptionGapScreen.assertsNothing(gap));
  }

  /**
   * An omission bullet holding one name of 400,000 characters with no extension after it. Each file
   * name pattern used to start again after every hyphen or dot of the name and read the rest of it:
   * 64,000 characters took 8 seconds a pattern.
   */
  @ParameterizedTest
  @ValueSource(strings = {"a-", "a.", "-_"})
  void aLongNameInAnOmissionBulletIsReadOnce(String unit) {
    var gap = "The description does not mention the README or " + unit.repeat(200_000) + "!";

    assertTrue(
        assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            () -> DescriptionGapScreen.falseOmission(gap, "Rewrites the README.")));
  }

  /** A path ending in 400,000 full stops and a letter: the stops are read once, not from each. */
  @Test
  void aLongRunOfFullStopsInsideANameIsReadOnce() {
    var gap =
        "The description does not mention the README or docs/api/" + ".".repeat(400_000) + "x";

    // Of the two names only the README is in the text, which is not most of them.
    assertFalse(
        assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            () -> DescriptionGapScreen.falseOmission(gap, "Rewrites the README.")));
  }

  /**
   * A bullet of 130,000 single quotes that each open a passage nothing closes: every one is
   * followed by a letter. Each used to be read to the end of the line: 16,000 characters took 0.8
   * seconds.
   */
  @Test
  void quotesThatNeverCloseAreReadOnce() {
    var gap = "The description says" + " 'a".repeat(130_000);

    assertFalse(
        assertTimeoutPreemptively(
            Duration.ofSeconds(10), () -> DescriptionGapScreen.misquotes(gap, "rows are kept")));
    assertFalse(
        assertTimeoutPreemptively(
            Duration.ofSeconds(10), () -> DescriptionGapScreen.assertsNothing(gap)));
  }

  /**
   * A quote of 400,000 opening brackets that nothing closes. Each used to be read to the end of the
   * quote: 16,000 characters took 0.8 seconds.
   */
  @Test
  void bracketsThatNeverCloseInAQuoteAreReadOnce() {
    var quote = "rows are kept " + "[".repeat(400_000) + " for a day";

    assertTrue(
        assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            () -> DescriptionGapScreen.appearsIn(quote, "rows are kept for a day")));
  }

  /** The patterns names were found with before, which the names found now are held to. */
  private static final List<Pattern> NAMED_FILES_BEFORE =
      List.of(
          Pattern.compile("(?<![\\w/.-])[\\w.-]*+(?:/[\\w.-]++){2,}+"),
          Pattern.compile("\\b[\\w.-]++/(?![\\w-]|\\.\\w)"),
          Pattern.compile("\\b[\\w-]++\\.(?:md|ya?ml|json|toml|xml|txt|sh|env|cfg|ini|lock)\\b"),
          Pattern.compile("\\b[\\w-]++\\.(?:java|kts?|scala|py|go|rs|zig|c|h|rb|php|cs)\\b"),
          Pattern.compile("\\b[\\w-]++\\.(?:[jt]sx?|mjs|vue|html|css|sql|gradle|properties)\\b"),
          Pattern.compile("(?i)\\b[\\w]++-ci\\b"),
          Pattern.compile("\\b(?:Dockerfile|Containerfile|Makefile|Jenkinsfile|README)\\b"));

  private static final Pattern TRAILING_DOTS_BEFORE = Pattern.compile("\\.++$");

  private static final Pattern OMISSION_BEFORE = Pattern.compile("\\[[^]]*+]|\\.{3}|…");

  /**
   * What the random bullets are made of: what a name holds, what ends one, what is neither, and a
   * combining mark.
   */
  private static final String[] NAME_PIECES = {
    "a", "B", "7", "_", "-", "-", ".", ".", "/", "/", " ", "\n", "é", ".md", ".c", ".ts", ".go",
    "-ci", "README", ",", "x.yml", "\u0301"
  };

  private static final String[] OMISSION_PIECES = {"[", "[", "]", ".", ".", "…", "a", " ", "\n"};

  private static String randomText(Random random, String[] pieces, int most) {
    var text = new StringBuilder();
    int count = random.nextInt(most);
    for (int piece = 0; piece < count; piece++) {
      text.append(pieces[random.nextInt(pieces.length)]);
    }
    return text.toString();
  }

  private static List<String> namesBefore(String gap) {
    var names = new LinkedHashSet<String>();
    for (var pattern : NAMED_FILES_BEFORE) {
      var m = pattern.matcher(gap);
      while (m.find()) {
        names.add(TRAILING_DOTS_BEFORE.matcher(m.group()).replaceAll("").toLowerCase(Locale.ROOT));
      }
    }
    return List.copyOf(names);
  }

  @Test
  void aNameStartsAtItsFirstWordCharacter() {
    assertEquals(
        List.of("docs/api/v2", "ops/", "a-b.md", "x.yml", "python-ci", "readme"),
        List.copyOf(
            DescriptionGapScreen.namedFiles(
                "README, docs/api/v2., ops/, --a-b.md, -x.yml and the python-ci job")));
    // A name that follows straight on another starts at the hyphen between them.
    assertEquals(
        List.of("a.md", "-b.md"), List.copyOf(DescriptionGapScreen.namedFiles("a.md-b.md")));
    assertEquals(List.of("b/"), List.copyOf(DescriptionGapScreen.namedFiles("..b/ -- .")));
  }

  /**
   * One rule places every start: a combining mark is a word character on a letter or digit, and on
   * nothing else. On a letter it carries the word on into the name, which then starts at the first
   * hyphen or full stop; on a hyphen or at the start of the text the word starts after it, and so
   * does the name.
   */
  @ParameterizedTest
  @MethodSource("namesBesideACombiningMark")
  void aCombiningMarkIsPartOfAWordOnlyOnALetterOrDigit(String gap, List<String> names) {
    assertEquals(names, namesBefore(gap), () -> "the names the patterns found in: " + gap);
    assertNamedAsBefore(gap);
  }

  private static void assertNamedAsBefore(String gap) {
    assertEquals(
        namesBefore(gap),
        List.copyOf(DescriptionGapScreen.namedFiles(gap)),
        () -> "the names in: " + gap);
  }

  private static Stream<Arguments> namesBesideACombiningMark() {
    var afterTheWord = List.of("-b.md");
    var whole = List.of("a-b.md");
    return Stream.of(
        Arguments.of("e\u0301a-b.md", afterTheWord),
        Arguments.of("e\u0301a.b/", List.of(".b/")),
        Arguments.of("e\u0301-/", List.of("-/")),
        Arguments.of("7\u0301a-b.md", afterTheWord),
        Arguments.of("e\u0301\u0301a-b.md", afterTheWord),
        Arguments.of("\u0301a-b.md", whole),
        Arguments.of("-\u0301a-b.md", whole),
        Arguments.of(" \u0301a.b/", List.of("a.b/")),
        Arguments.of("e\u0301 a-b.md", whole));
  }

  /**
   * What the bullets about combining marks are made of: what a name holds, letters and digits of
   * other scripts, and marks of every kind, in and beyond the basic plane, whole and as the halves
   * of a pair.
   */
  private static final String[] MARKED_NAME_PIECES = {
    "a",
    "7",
    "_",
    "-",
    ".",
    "/",
    " ",
    ".md",
    "-ci",
    "é",
    "\u0663",
    "\u0301",
    "\u0300",
    "\u0903",
    "\u20DD",
    "\uD834\uDD67",
    "\uD835\uDC00",
    "\uD834",
    "\uDD67"
  };

  @Test
  void randomBulletsOfCombiningMarksNameTheFilesThePatternsFoundInThem() {
    var random = new Random(1523);
    for (int round = 0; round < 150_000; round++) {
      var gap = randomText(random, MARKED_NAME_PIECES, 12);
      assertNamedAsBefore(gap);
    }
  }

  @Test
  void randomBulletsNameTheFilesThePatternsFoundInThem() {
    var random = new Random(1501);
    for (int round = 0; round < 150_000; round++) {
      var gap = randomText(random, NAME_PIECES, 14);
      assertNamedAsBefore(gap);
    }
  }

  @Test
  void aQuoteIsSplitAtItsOmissions() {
    assertEquals(
        List.of("the cache ", " bounded", " by ", "TTL [and"),
        DescriptionGapScreen.betweenOmissions("the cache [is] bounded... by …TTL [and"));
    assertEquals(List.of("", ""), DescriptionGapScreen.betweenOmissions("[]"));
    assertEquals(List.of(""), DescriptionGapScreen.betweenOmissions(""));
  }

  /** The parts are those the pattern split a quote into, but for the empty ones that end it. */
  @Test
  void randomQuotesAreSplitWhereThePatternSplitThem() {
    var random = new Random(1501);
    for (int round = 0; round < 150_000; round++) {
      var quote = randomText(random, OMISSION_PIECES, 14);
      assertEquals(
          withoutEmptyEnd(List.of(OMISSION_BEFORE.split(quote))),
          withoutEmptyEnd(DescriptionGapScreen.betweenOmissions(quote)),
          () -> "the parts of: " + quote);
    }
  }

  private static List<String> withoutEmptyEnd(List<String> parts) {
    var kept = new ArrayList<>(parts);
    while (!kept.isEmpty() && kept.getLast().isEmpty()) {
      kept.removeLast();
    }
    return kept;
  }

  @Test
  void lettersCarryingOnAStemAreFoundAnywhereAfterItInTheWord() {
    var source = DescriptionGapScreen.normalize("the internationalisation of 2 labels");

    assertTrue(DescriptionGapScreen.appearsIn("inter[n]ation[al]isation of", source));
    assertTrue(DescriptionGapScreen.appearsIn("inter[n]nation[al]tion of", source));
    assertTrue(DescriptionGapScreen.appearsIn("the inter[n]tion[s] of", source));
    assertTrue(DescriptionGapScreen.appearsIn("inter[n]isation", source));
    // The letters must come after the stem, in order, and end the word when the quote ends it.
    assertFalse(DescriptionGapScreen.appearsIn("inter[n]ter of", source));
    assertFalse(DescriptionGapScreen.appearsIn("inter[n]tion[al]nation[s] of", source));
    assertFalse(DescriptionGapScreen.appearsIn("inter[n]isa of", source));
    assertFalse(DescriptionGapScreen.appearsIn("inter[n]nation", source));
    assertFalse(DescriptionGapScreen.appearsIn("internationalisation[s]of", source));
    assertTrue(
        DescriptionGapScreen.appearsIn(
            "lab[el]2 rows", DescriptionGapScreen.normalize("lab2 rows")));
    assertFalse(
        DescriptionGapScreen.appearsIn(
            "lab[el]2 rows", DescriptionGapScreen.normalize("label rows")));
  }

  /**
   * A quote of many stems, each carried on by letters or directly by the next stem, against one
   * long word that holds them all but does not end as the quote does. The pattern tried every way
   * the stems could share the word.
   */
  @ParameterizedTest
  @ValueSource(strings = {"bbb[s]", "\uE000", "\uE000 \uE000b"})
  void aWordIsReadOnceForAllTheStemsOfAQuote(String stem) {
    var quote = "abc[s]" + stem.repeat(30);
    var word = "abc" + "b".repeat(50_000);

    assertFalse(
        assertTimeoutPreemptively(
            Duration.ofSeconds(10), () -> DescriptionGapScreen.appearsIn(quote, word + "1 x")));
    assertTrue(
        assertTimeoutPreemptively(
            Duration.ofSeconds(10), () -> DescriptionGapScreen.appearsIn(quote, word + " x")));
  }

  /** The pattern a part of a quote was compiled to, before a stem's ending was read once. */
  private static Pattern needleBefore(String part) {
    var segments = part.split("\uE000", -1);
    var body = new StringBuilder();
    for (var i = 0; i < segments.length; i++) {
      var words = DescriptionGapScreen.normalize(segments[i]);
      if (!words.isEmpty()) {
        if (!body.isEmpty() && !Character.isLetterOrDigit(segments[i].charAt(0))) {
          body.append(' ');
        }
        body.append(Pattern.quote(words));
      }
      if (i < segments.length - 1) {
        body.append("\\p{L}*");
      }
    }
    return body.isEmpty() ? null : Pattern.compile("(?<= )" + body + "(?= )");
  }

  /**
   * What the random parts are made of. Three of the pieces are the mark an inflection bracket
   * leaves (U+E000, written as an escape because the character itself shows as nothing), so a part
   * may hold several, start or end with one, and have one next to any other piece.
   */
  private static final String[] PART_PIECES = {
    "a", "a", "b", "ab", "1", " ", " ", "-", "\uE000", "\uE000", "\uE000", "𝐚", "é"
  };

  private static final String[] SOURCE_PIECES = {
    "a", "a", "a", "b", "b", "ab", "1", " ", "𝐚", "é"
  };

  /** Where a part is found from each place a search can start, the same as before. */
  @Test
  void randomPartsAreFoundWhereThePatternFoundThem() {
    var random = new Random(1445);
    int found = 0;
    int partsFound = 0;
    int stemmed = 0;
    int stemmedFound = 0;
    int severalStemsFound = 0;
    for (int round = 0; round < 150_000; round++) {
      var part = randomText(random, PART_PIECES, 9);
      var haystack =
          " " + DescriptionGapScreen.normalize(randomText(random, SOURCE_PIECES, 16)) + " ";
      var before = needleBefore(part);
      var now = DescriptionGapScreen.needle(part);
      assertEquals(before == null, now == null, () -> "a needle for: " + part);
      boolean foundHere = false;
      for (int from = 0; before != null && from < haystack.length(); from++) {
        var was = before.matcher(haystack);
        var is = now.matcher(haystack);
        int at = from;
        assertEquals(
            was.find(from) ? was.start() : -1,
            is.find(from) ? is.start() : -1,
            () -> "<" + part.replace('\uE000', '*') + "> in <" + haystack + "> from " + at);
        if (was.find(from)) {
          found++;
          foundHere = true;
        }
      }
      long stems = part.chars().filter(c -> c == '\uE000').count();
      partsFound += foundHere ? 1 : 0;
      stemmed += stems > 0 ? 1 : 0;
      stemmedFound += foundHere && stems > 0 ? 1 : 0;
      severalStemsFound += foundHere && stems > 1 ? 1 : 0;
    }
    assertTrue(found > 50_000, "many of the parts are found: " + found);
    assertTrue(partsFound > 9_000, "many rounds find their part: " + partsFound);
    // The stems are what the needle was rewritten for, so the rounds must keep holding them, and
    // keep finding parts that hold them.
    assertTrue(stemmed > 70_000, "many of the parts hold a stem: " + stemmed);
    assertTrue(stemmedFound > 8_000, "many parts holding a stem are found: " + stemmedFound);
    assertTrue(
        severalStemsFound > 3_000,
        "many parts holding several stems are found: " + severalStemsFound);
  }
}
