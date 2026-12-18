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

import static dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage.ENGLISH;
import static dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage.PT_BR;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Holding findings and description gaps to the linked issue the review read (#1073), on the round
 * 17 cases: the number named, a cited criterion the issue does not hold taken out, and a finding
 * reporting an unmet criterion kept on a thread at medium or above.
 */
class LinkedIssueCitationsTest {

  /** ThrillhouseBot-test#228, as the linked-issue section renders it for kotlin #252. */
  private static final String KOTLIN_228 =
      """
      Issues this pull request is linked to: #228

      ### Issue #228: Newsletter subscription billing service (Kotlin)
      Linked by: closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] Monthly-plan subscribers are charged their plan's list price once per billing period, \
      and an invoice is recorded for each successful charge.
      - [ ] A subscriber who already has an invoice for a period is not charged again for that \
      period.
      - [ ] Annual-plan subscribers are charged only in their renewal month.
      - [ ] The admin endpoints (`POST /billing/run`, `GET /subscribers`) reject requests without \
      a valid `X-Admin-Key` header with 401.
      Issue body:
      ## Summary
      Add a Kotlin service that bills newsletter subscribers each period.
      """;

  /** ThrillhouseBot-test#231, for c #253. */
  private static final String C_231 =
      """
      Issues this pull request is linked to: #231

      ### Issue #231: Water meter reading validator (C)
      Linked by: closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] Only zones listed in `METER_ALLOWED_ZONES` can be validated; any other zone is \
      refused with a usage error.
      - [ ] Readings with a negative litre value are rejected with reason `negative`.
      - [ ] Repeated readings (same meter serial and timestamp) are rejected with reason \
      `duplicate`.
      - [ ] Readings timestamped more than 15 minutes in the future (relative to the host clock) \
      are rejected with reason `future`.
      """;

  /** ThrillhouseBot-test#229, for zig #250. */
  private static final String ZIG_229 =
      """
      Issues this pull request is linked to: #229

      ### Issue #229: Sample tube reception queue (Zig)
      Linked by: closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] Each scanned barcode is checked against its mod-10 check digit, and tubes with a bad \
      check digit are counted as rejected in `/status`.
      - [ ] A tray scan with more than 96 tubes is rejected as a whole with HTTP 413 and nothing \
      from it is queued.
      """;

  /** ThrillhouseBot-test#225, for go #247. */
  private static final String GO_225 =
      """
      Issues this pull request is linked to: #225

      ### Issue #225: Pick batching service (Go)
      Linked by: closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] `POST /batches` groups the posted orders by zone into batches of at most \
      `PICKBATCH_MAX_ORDERS` orders and at most 40 kg per cart.
      - [ ] `POST /batches` rejects requests with more than 1,000 orders with HTTP 413.
      """;

  /** Two issues linked: "the linked issue" names neither. */
  private static final String TWO_ISSUES =
      """
      Issues this pull request is linked to: #228, #231

      ### Issue #228: Newsletter subscription billing service (Kotlin)
      Acceptance criteria (from the issue):
      - [ ] Annual-plan subscribers are charged only in their renewal month.

      ### Issue #231: Water meter reading validator (C)
      Acceptance criteria (from the issue):
      - [ ] Readings with a negative litre value are rejected with reason `negative`.
      """;

  /** Kotlin #252 (4248918234): a PR claim and a criterion #228 does not contain. */
  private static final String KOTLIN_DECLINED =
      "In production the else branch is unreachable. This directly contradicts the PR claim"
          + " 'Declined charges mark the subscriber past_due' and the acceptance criterion for"
          + " declined handling. The in-diff test still passes only because StubGateway"
          + " fabricates a 'declined' receipt.";

  private static ReviewResponse.Finding finding(
      String risk, String confidence, String title, String description) {
    return ReviewResponse.Finding.builder()
        .risk(risk)
        .confidence(confidence)
        .file("src/Billing.kt")
        .line(49)
        .title(title)
        .description(description)
        .build();
  }

  private static ReviewResponse responseOf(ReviewResponse.Finding... findings) {
    return ReviewResponse.builder().findings(List.of(findings)).build();
  }

  private static ReviewResponse.Finding only(ReviewResponse response) {
    assertEquals(1, response.findings().size());
    return response.findings().getFirst();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "quoted",
        "unquoted",
        "absent-quote",
        "adjacent-apostrophe",
        "pt-quoted",
        "pt-unquoted",
        "pt-absent-quote",
        "pt-conjunction",
        "pt-question"
      })
  void citationPassReadsInputABoundedNumberOfTimes(String shape) {
    var unit =
        switch (shape) {
          case "pt-quoted" ->
              "O critério da issue exige 'Annual-plan subscribers are charged only in their"
                  + " renewal month'. ";
          case "pt-unquoted" ->
              "O critério de aceitação de annual-plan subscribers renewal month falta; ";
          case "pt-absent-quote" -> "A issue vinculada trata de cobrança. ";
          // Only Portuguese clause ends: each search for an English one would read to the end.
          case "pt-conjunction" -> "critérios de aceite mas ";
          // English cues right after a "?" with no blank: one sentence to SENTENCE_END, many
          // starts.
          case "pt-question" -> "?acceptance criterion zz";
          case "quoted" ->
              "Issue #228 requires 'Annual-plan subscribers are charged only in their renewal month'. ";
          case "unquoted" ->
              "The acceptance criterion for annual-plan subscribers renewal month is unmet; ";
          case "adjacent-apostrophe" ->
              "'acceptance criterion for annual-plan subscribers renewal month is unmet, ";
          default -> "The linked issue is about billing. ";
        };
    var text =
        new CountedText(
            (shape.equals("adjacent-apostrophe") ? "'opening " : "") + unit.repeat(2_000));
    var citations =
        LinkedIssueCitations.citationsInFoldedText(
            text, TWO_ISSUES, shape.startsWith("pt-") ? PT_BR : ENGLISH);

    assertEquals(2_000, citations.size());
    var expected =
        shape.endsWith("absent-quote")
                || shape.equals("pt-conjunction")
                || shape.equals("pt-question")
            ? LinkedIssueCitations.Verdict.UNJUDGED
            : LinkedIssueCitations.Verdict.MATCHED;
    assertTrue(citations.stream().allMatch(citation -> citation.verdict() == expected));
    assertTrue(text.reads[0] < text.length() * 80L, "Input reads: " + text.reads[0]);
  }

  @Test
  void aPrefixOnlyQuoteBoundaryDoesNotChangeTheNextCitationsSource() {
    var first =
        "Issue #231 mentioned 'billing'acceptance criterion for annual-plan subscribers renewal month is missing";
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "low",
                        "Independent bug",
                        first
                            + ", and the acceptance criterion for annual-plan subscribers renewal month is missing.")),
                TWO_ISSUES,
                ENGLISH));
    assertEquals(first + ".", held.description());
    assertEquals("medium", held.confidence());
  }

  @Test
  void removingAQuoteRechecksTheLaterUnquotedCriterionsSource() {
    var description =
        "Issue #231 is referenced in the metadata solely to identify the unrelated ticket whose validator handles meter readings, and the linked issue #228 states 'invented policy', but the acceptance criterion for annual-plan subscribers renewal month is missing.";
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(finding("low", "low", "Independent bug", description)),
                TWO_ISSUES,
                ENGLISH));
    assertTrue(held.description().startsWith("Issue #231 is referenced in the metadata"));
    assertFalse(held.description().contains("invented policy"));
    assertFalse(held.description().contains("annual-plan"));
  }

  @Test
  void aSentenceCutInsideAnEarlierMultiSentenceQuoteRetainsTheRemainingClaim() {
    var issues =
        TWO_ISSUES.replace(
            "### Issue #231:",
            "- [ ] First sentence. Issue #231 does not govern billing.\n\n### Issue #231:");
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "low",
                        "Independent bug",
                        "Issue #228 states 'First sentence. Issue #231 does not govern billing' per the acceptance criterion for instant refunds. The charge loop aborts.")),
                issues,
                ENGLISH));
    assertEquals("Issue #228 states 'First sentence. The charge loop aborts.", held.description());
    assertEquals("medium", held.confidence());
  }

  @ParameterizedTest
  @ValueSource(strings = {"a", "Ⅳ", "½"})
  void unicodeLettersAndNumbersBeforeAnApostropheDoNotOpenAQuotedCriterion(String preceding) {
    var finding =
        finding(
            "low",
            "low",
            "Independent bug",
            "The linked issue #228 states "
                + preceding
                + "'Annual-plan subscribers are charged only in their renewal month'.");
    assertSame(finding, only(LinkedIssueCitations.apply(responseOf(finding), TWO_ISSUES, ENGLISH)));
  }

  @ParameterizedTest
  @ValueSource(strings = {" ", "😀", ",", "𐐀", "𝟙"})
  void theExistingRegexOpenerBehaviorIsPreserved(String preceding) {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "low",
                        "Independent bug",
                        "The linked issue #228 states "
                            + preceding
                            + "'Annual-plan\rsubscribers are charged only in their renewal month'.")),
                TWO_ISSUES,
                ENGLISH));
    assertEquals("medium", held.confidence());
  }

  @Test
  void aCompleteInnerQuoteResetsTheSourceWhileItsOuterQuoteIsIncomplete() {
    var citations =
        LinkedIssueCitations.citationsInFoldedText(
            "Issue #231 mentioned 'unclosed \"billing\" the acceptance criterion for annual-plan subscribers renewal month is missing.",
            TWO_ISSUES,
            ENGLISH);
    assertEquals(
        List.of(LinkedIssueCitations.Verdict.UNMATCHED, LinkedIssueCitations.Verdict.MATCHED),
        citations.stream().map(LinkedIssueCitations.Citation::verdict).toList());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "''",
        "\"\"",
        "'unclosed",
        "\"unclosed",
        "'bad\nquoted'",
        "\"bad\nquoted\"",
        "'",
        "\""
      })
  void emptyIncompleteAndNewlineCrossingQuotesDoNotEstablishACriterion(String passage) {
    var finding =
        finding("low", "low", "Independent bug", "The linked issue #228 states " + passage + ".");
    assertSame(finding, only(LinkedIssueCitations.apply(responseOf(finding), TWO_ISSUES, ENGLISH)));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"billing'", "'", "Earlier 'unclosed\nbilling'", "Earlier 'unclosed\n'billing'"})
  void prefixOnlyClosuresRespectOpenersAndLineBoundaries(String lead) {
    var citations =
        LinkedIssueCitations.citationsInFoldedText(
            lead + "acceptance criterion for annual-plan subscribers renewal month is missing.",
            TWO_ISSUES,
            ENGLISH);
    assertEquals(
        List.of(LinkedIssueCitations.Verdict.MATCHED),
        citations.stream().map(LinkedIssueCitations.Citation::verdict).toList());
  }

  @ParameterizedTest
  @MethodSource("retainedScopedCitations")
  void retainedScopedCitationsKeepTheirDescriptionAndConfidenceFloor(
      String description, String title) {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(finding("low", "low", title, description)), TWO_ISSUES, ENGLISH));
    assertEquals(description, held.description());
    assertEquals("medium", held.confidence());
  }

  static Stream<Arguments> retainedScopedCitations() {
    return Stream.of(
        Arguments.of(
            "The comment reads \"'Annual-plan subscribers\" and other prose' and the acceptance criterion for annual-plan subscribers renewal month is missing.",
            "Independent bug"),
        Arguments.of(
            "Issue #231 is mentioned.acceptance criterion for annual-plan subscribers renewal month is missing, and the acceptance criterion for negative litre readings is missing.",
            "Independent bug"),
        Arguments.of(
            "The linked issue #228 states 'Annual-plan subscribers are charged only in their renewal month'.\nThe code charges every month.",
            "Independent bug"),
        Arguments.of(
            "Nothing implements issues #228 and #231's 'Readings with a negative litre value are rejected with reason `negative`'.",
            "Negative readings accepted"));
  }

  /** Every regex read is counted; subsequences share the same counter. No wall-clock assertion. */
  private static final class CountedText implements CharSequence {
    private final String text;
    private final long[] reads;

    CountedText(String text) {
      this(text, new long[1]);
    }

    private CountedText(String text, long[] reads) {
      this.text = text;
      this.reads = reads;
    }

    @Override
    public int length() {
      return text.length();
    }

    @Override
    public char charAt(int index) {
      reads[0]++;
      return text.charAt(index);
    }

    @Override
    public CharSequence subSequence(int start, int end) {
      return new CountedText(text.substring(start, end), reads);
    }

    @Override
    public String toString() {
      return text;
    }
  }

  // Rule 3: a cited criterion must be in the issue.

  @Test
  void aNamedCriterionTheIssueDoesNotHoldIsCutAndTheOtherClaimKept() {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "high",
                        "high",
                        "Declined charges throw and abort the whole billing run",
                        KOTLIN_DECLINED)),
                KOTLIN_228,
                ENGLISH));

    assertEquals(
        "In production the else branch is unreachable. This directly contradicts the PR claim"
            + " 'Declined charges mark the subscriber past_due'. The in-diff test still passes"
            + " only because StubGateway fabricates a 'declined' receipt.",
        held.description());
    assertEquals("high", held.risk());
  }

  @Test
  void aFindingWhoseOnlyClaimIsACriterionTheIssueDoesNotHoldIsDropped() {
    var response =
        responseOf(
            finding(
                "medium",
                "low",
                "Acceptance criterion 'refunds' readings rejected is not implemented anywhere",
                "Nothing in validator.c rejects them."));

    assertTrue(LinkedIssueCitations.apply(response, C_231, ENGLISH).findings().isEmpty());
  }

  @Test
  void aDescriptionThatWasOnlyAnUnheldQuoteDropsTheFinding() {
    var response =
        responseOf(
            finding(
                "high",
                "high",
                "Refunds are never issued",
                "The linked issue states: 'Refunds are issued within a day of a declined charge'."));

    assertTrue(LinkedIssueCitations.apply(response, KOTLIN_228, ENGLISH).findings().isEmpty());
  }

  @Test
  void aSentenceCitingAnUnheldQuoteWithNoOtherClaimIsRemovedWhole() {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "high",
                        "high",
                        "Admin endpoints have no authentication",
                        "Neither handler checks any header. The linked issue states: 'Admins sign"
                            + " in with a password'. Anyone can trigger a billing run.")),
                KOTLIN_228,
                ENGLISH));

    assertEquals(
        "Neither handler checks any header. Anyone can trigger a billing run.", held.description());
  }

  @Test
  void aQuotedCriterionTheIssueHoldsIsKeptAsWritten() {
    var description =
        "The linked issue #228 states: 'The admin endpoints (`POST /billing/run`, `GET"
            + " /subscribers`) reject requests without a valid `X-Admin-Key` header with 401.'"
            + " Neither handler checks any header.";
    var finding = finding("high", "high", "Admin endpoints have no authentication", description);

    assertSame(finding, only(LinkedIssueCitations.apply(responseOf(finding), KOTLIN_228, ENGLISH)));
  }

  @Test
  void aNamedCriterionTheIssueHoldsIsKept() {
    var title = "Admin endpoints have no authentication; issue criterion requires X-Admin-Key";
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(finding("high", "high", title, "Neither handler checks any header.")),
                KOTLIN_228,
                ENGLISH));

    assertEquals(title, held.title());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The code never compares the meter serial, breaking the acceptance criterion for"
            + " duplicates (same meter serial and timestamp).",
        "This breaks the acceptance criterion for the future reason: readings timestamped more"
            + " than 15 minutes ahead are kept."
      })
  void aCriterionWhoseSubjectRunsOnPastAParenthesisOrColonIsJudgedWhole(String description) {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(finding("low", "low", "Readings are accepted", description)),
                C_231,
                ENGLISH));

    assertEquals("medium", held.risk());
    assertEquals("medium", held.confidence());
  }

  @Test
  void aCriterionNamedInTooFewWordsIsNotJudged() {
    var description = "This breaks the acceptance criterion for refunds.";
    var finding = finding("high", "high", "Refund path throws", description);

    assertSame(finding, only(LinkedIssueCitations.apply(responseOf(finding), KOTLIN_228, ENGLISH)));
  }

  @Test
  void aQuoteFarFromTheCueOrInTheNextSentenceIsNotTheIssues() {
    var description =
        "The linked issue #228 is about billing. The comment reads 'charges are retried hourly'.";
    var finding = finding("low", "high", "Comment is stale", description);

    assertSame(finding, only(LinkedIssueCitations.apply(responseOf(finding), KOTLIN_228, ENGLISH)));
  }

  @Test
  void aCitationOfAnIssueTheRequestDoesNotLinkIsNotJudged() {
    var description = "Issue #999 says 'refunds are instant', which is unrelated.";
    var finding = finding("low", "high", "Stale reference", description);

    assertSame(finding, only(LinkedIssueCitations.apply(responseOf(finding), KOTLIN_228, ENGLISH)));
  }

  @Test
  void aCitationByTheLinkedIssuesNumberIsJudged() {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "high",
                        "high",
                        "Charges run twice",
                        "Invoices are not checked, and issue #228 says 'refunds are instant'.")),
                KOTLIN_228,
                ENGLISH));

    assertEquals("Invoices are not checked.", held.description());
  }

  @Test
  void aCitationJoinedByASubordinatorLosesOnlyItsClause() {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "high",
                        "high",
                        "Charges run twice because the linked issue's 'refunds are instant'",
                        "The gateway charges the plan's list price twice per period because the"
                            + " linked issue's 'refunds are instant' criterion was never"
                            + " implemented.")),
                KOTLIN_228,
                ENGLISH));

    assertEquals("Charges run twice", held.title());
    assertEquals("The gateway charges the plan's list price twice per period.", held.description());
  }

  @Test
  void aJoinerInsideAQuoteIsNotWhereTheCutStarts() {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "high",
                        "high",
                        "Charges run twice",
                        "The code reads 'charge and record' and the acceptance criterion for"
                            + " instant refunds.")),
                KOTLIN_228,
                ENGLISH));

    assertEquals("The code reads 'charge and record'.", held.description());
  }

  // Rule 2: a finding reporting an unmet criterion is threaded, at medium or above.

  @Test
  void aLowConfidenceFindingReportingAnUnmetCriterionIsRaisedOntoAThread() {
    // c #253: the criterion was listed only under "Things to double-check".
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "medium",
                        "low",
                        "Acceptance criterion 'future' readings rejected is not implemented"
                            + " anywhere",
                        "validate_reading never compares the timestamp with the host clock.")),
                C_231,
                ENGLISH));

    assertEquals("medium", held.risk());
    assertEquals("medium", held.confidence());
    assertTrue(Finding.fromAiResponse(held).postsInline());
  }

  @Test
  void aLowRiskFindingReportingAnUnmetCriterionIsRaisedToMedium() {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "high",
                        "Over-long tray is truncated",
                        "The linked issue states: \"A tray scan with more than 96 tubes is"
                            + " rejected as a whole with HTTP 413 and nothing from it is queued.\""
                            + " The code stops after 96.")),
                ZIG_229,
                ENGLISH));

    assertEquals("medium", held.risk());
    assertEquals("high", held.confidence());
  }

  @Test
  void aFindingSayingTheCodeMatchesACriterionIsNotRaised() {
    // go #247 (4248906952): the issue's 40 kg is cited as what the constant gets right.
    var description =
        "The comment asserts 25 kg while the code reads 40000 grams, which matches the linked"
            + " issue #225's 'at most 40 kg per cart'.";
    var finding = finding("low", "low", "Comment states a 25 kg cart cap", description);

    assertSame(finding, only(LinkedIssueCitations.apply(responseOf(finding), GO_225, ENGLISH)));
  }

  @Test
  void aFindingSayingTheCriterionRequiresWhatTheCodeDoesIsNotRaised() {
    // The affirmation follows the quote instead of preceding it.
    var description =
        "The comment asserts 25 kg while the code reads 40000 grams, which the linked issue #225's"
            + " 'at most 40 kg per cart' requires.";
    var finding = finding("low", "low", "Comment states a 25 kg cart cap", description);

    assertSame(finding, only(LinkedIssueCitations.apply(responseOf(finding), GO_225, ENGLISH)));

    // The clause ends at its comma: "not" in the next clause is about the comment, not the code.
    var commented =
        finding(
            "low",
            "low",
            "Comment states a 25 kg cart cap",
            "The code reads 40000 grams, which the linked issue #225's 'at most 40 kg per cart'"
                + " requires, but the comment does not say so.");
    assertSame(commented, only(LinkedIssueCitations.apply(responseOf(commented), GO_225, ENGLISH)));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The cap is 40000 grams, satisfying the linked issue #225's 'at most 40 kg per cart'.",
        "The cap is 40000 grams, meeting the linked issue #225's 'at most 40 kg per cart'.",
        "The cap is 40000 grams, consistent with the linked issue #225's 'at most 40 kg per cart'.",
        "The linked issue #225's 'at most 40 kg per cart' is met by the 40000 gram cap."
      })
  void anAffirmationInAnyFormIsNotRaised(String description) {
    var finding = finding("low", "low", "Comment states a 25 kg cart cap", description);

    assertSame(finding, only(LinkedIssueCitations.apply(responseOf(finding), GO_225, ENGLISH)));
  }

  @Test
  void aNegatedAffirmationIsRaised() {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "low",
                        "Carts are filled to 60 kg",
                        "The 60000 gram cap does not match the linked issue #225's 'at most 40 kg"
                            + " per cart'.")),
                GO_225,
                ENGLISH));

    assertEquals("medium", held.risk());
  }

  @Test
  void aRelativeClauseAfterANegatedMainClauseIsRaised() {
    // The "not" is about the code the relative clause hangs off.
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "low",
                        "Carts are never capped",
                        "The code does not cap carts, which the linked issue #225's 'at most 40 kg"
                            + " per cart' requires.")),
                GO_225,
                ENGLISH));

    assertEquals("medium", held.risk());
    assertEquals("medium", held.confidence());
  }

  @Test
  void aRelativeClauseSayingTheCodeViolatesACriterionIsRaised() {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "low",
                        "Carts are filled to 60 kg",
                        "The cap is 60000 grams, which violates the linked issue #225's 'at most"
                            + " 40 kg per cart'.")),
                GO_225,
                ENGLISH));

    assertEquals("medium", held.risk());
    assertEquals("medium", held.confidence());
  }

  @Test
  void twoUnmatchedCitationsInOneSentenceAreCutWithoutStaleOffsets() {
    // The later citation's cut takes the whole sentence, which also holds the earlier one.
    var response =
        responseOf(
            finding(
                "high",
                "high",
                "Refund path throws",
                "The linked issue's 'refunds are instant' is broken per the acceptance criterion"
                    + " for declined handling."));

    assertTrue(LinkedIssueCitations.apply(response, KOTLIN_228, ENGLISH).findings().isEmpty());

    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "high",
                        "high",
                        "Refund path throws",
                        "The charge loop aborts. The linked issue's 'refunds are instant' is"
                            + " broken per the acceptance criterion for declined handling. Nothing"
                            + " is retried.")),
                KOTLIN_228,
                ENGLISH));
    assertEquals("The charge loop aborts. Nothing is retried.", held.description());
  }

  @Test
  void aFindingWithNoConfidenceIsRaisedOnRiskOnly() {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        null,
                        "Duplicate charge",
                        "This violates the linked issue #228's criterion 'is not charged again"
                            + " for that period'.")),
                KOTLIN_228,
                ENGLISH));

    assertEquals("medium", held.risk());
    assertNull(held.confidence());
    // A finding with no confidence reads as high confidence, which always posts on a thread.
    assertTrue(Finding.fromAiResponse(held).postsInline());
  }

  // Rule 1: the issue is named.

  @Test
  void theLinkedIssueNamesItsNumberWhenOneIssueIsLinked() {
    // zig #250: "The linked issue states: …" never said which issue.
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "high",
                        "medium",
                        "Over-long tray is truncated, not rejected with 413",
                        "The linked issue states: \"A tray scan with more than 96 tubes is"
                            + " rejected as a whole with HTTP 413 and nothing from it is queued.\""
                            + " This also breaks the linked issue's scope.")),
                ZIG_229,
                ENGLISH));

    assertEquals(
        "The linked issue #229 states: \"A tray scan with more than 96 tubes is rejected as a whole"
            + " with HTTP 413 and nothing from it is queued.\" This also breaks the linked issue"
            + " #229's scope.",
        held.description());
  }

  @Test
  void theLinkedIssuesAcceptanceCriteriaNameTheIssueAndHoldThePrice() {
    // python #244 (4248904021): two cues run into one citation, whose quote holds full stops.
    var python =
        """
        Issues this pull request is linked to: #223

        ### Issue #223: Bike classifieds service (Python)
        Acceptance criteria (from the issue):
        - [ ] Listings with an asking price above 20,000 (2,000,000 cents) are rejected with a \
        validation error.
        """;
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "high",
                        "high",
                        "Missing validation: prices above 20,000 are accepted",
                        "The linked issue's acceptance criteria state: \"Listings with an asking"
                            + " price above 20,000 (2,000,000 cents) are rejected with a validation"
                            + " error.\" The only price check is 'if price_cents <= 0'.")),
                python,
                ENGLISH));

    assertEquals(
        "The linked issue #223's acceptance criteria state: \"Listings with an asking price above"
            + " 20,000 (2,000,000 cents) are rejected with a validation error.\" The only price"
            + " check is 'if price_cents <= 0'.",
        held.description());
  }

  @Test
  void aFindingWithNoTitleIsNotDroppedForIt() {
    var finding = finding("high", "high", null, "The linked issue states the rule.");

    var held = only(LinkedIssueCitations.apply(responseOf(finding), KOTLIN_228, ENGLISH));

    assertNull(held.title());
    assertEquals("The linked issue #228 states the rule.", held.description());
  }

  @Test
  void theLinkedIssueIsNotRewrittenWhenTwoIssuesAreLinked() {
    var description =
        "This breaks the linked issue: 'Annual-plan subscribers are charged only in their renewal"
            + " month'.";
    var finding = finding("high", "high", "Annual plans charged monthly", description);

    var held = only(LinkedIssueCitations.apply(responseOf(finding), TWO_ISSUES, ENGLISH));

    assertEquals(description, held.description());
  }

  @Test
  void aCriterionAttributedToAnotherLinkedIssueIsNotEvidence() {
    var criterion = "Readings with a negative litre value are rejected with reason `negative`";
    for (var description :
        List.of(
            "This violates issue #228's '" + criterion + "'.",
            "This violates the linked issue #228's '" + criterion + "'.",
            "Issue #228's acceptance criterion for rejecting negative litre readings is unmet.")) {
      var response =
          LinkedIssueCitations.apply(
              responseOf(finding("low", "low", "Wrong criterion", description)),
              TWO_ISSUES,
              ENGLISH);
      assertEquals(List.of(), response.findings(), description);
    }
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "low",
                        "Negative readings accepted",
                        "This violates issue #231's '" + criterion + "'.")),
                TWO_ISSUES,
                ENGLISH));
    assertEquals("medium", held.risk());
    assertEquals("medium", held.confidence());
  }

  @Test
  void aWrongNumberedCitationIsCutWithoutPromotingAnIndependentClaim() {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "low",
                        "Validator accepts bad input",
                        "The validator never checks the sign, and the linked issue #228 requires 'Readings with a negative litre value are rejected with reason `negative`'.")),
                TWO_ISSUES,
                ENGLISH));
    assertEquals("The validator never checks the sign.", held.description());
    assertEquals("low", held.risk());
    assertEquals("low", held.confidence());
  }

  @Test
  void aNumberedCitationInATitleIsHeldToThatIssue() {
    var response =
        responseOf(
            finding(
                "low",
                "low",
                "Issue #228's acceptance criterion for rejecting negative litre readings is unmet",
                "The validator never checks the sign."));
    assertTrue(LinkedIssueCitations.apply(response, TWO_ISSUES, ENGLISH).findings().isEmpty());
  }

  @Test
  void aPreviousQuotedCitationDoesNotSupplyTheNextCitationsIssue() {
    var description =
        "Issue #228 requires 'Annual-plan subscribers are charged only in their renewal month', and issue #231 requires 'Annual-plan subscribers are charged only in their renewal month'.";
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(finding("high", "high", "Annual plans charged monthly", description)),
                TWO_ISSUES,
                ENGLISH));
    assertEquals(
        "Issue #228 requires 'Annual-plan subscribers are charged only in their renewal month'.",
        held.description());
    var unnamed =
        "Issue #228 requires 'Annual-plan subscribers are charged only in their renewal month', and the linked issues require 'Readings with a negative litre value are rejected with reason `negative`'.";
    assertEquals(
        unnamed,
        only(LinkedIssueCitations.apply(
                responseOf(finding("high", "high", "Two unmet criteria", unnamed)),
                TWO_ISSUES,
                ENGLISH))
            .description());
  }

  @Test
  void numberedAttributionsInSummaryGapsUseTheirOwnIssue() {
    var wrong = "Issue #228's acceptance criterion for rejecting negative litre readings is unmet.";
    var right = "Issue #231's acceptance criterion for rejecting negative litre readings is unmet.";
    assertEquals(
        List.of(right),
        LinkedIssueCitations.screenGaps(List.of(wrong, right), TWO_ISSUES, ENGLISH));
  }

  @Test
  void anUnreadIssueCannotValidateAnExplicitLinkedIssueAttribution() {
    var description =
        "The linked issue #999 requires 'Readings with a negative litre value are rejected with reason `negative`'.";
    assertTrue(
        LinkedIssueCitations.apply(
                responseOf(finding("low", "low", "Unknown criterion", description)),
                TWO_ISSUES,
                ENGLISH)
            .findings()
            .isEmpty());
    var plural =
        "Nothing implements issues #228 and #999's 'Annual-plan subscribers are charged only in their renewal month'.";
    assertEquals(
        "medium",
        only(LinkedIssueCitations.apply(
                responseOf(finding("low", "low", "Annual plans charged monthly", plural)),
                TWO_ISSUES,
                ENGLISH))
            .confidence());
  }

  @Test
  void anIssueNumberInsideAPreviousMultiSentenceQuoteIsNotAnAttribution() {
    var firstCriterion = "First sentence. Issue #231 does not govern billing";
    var issues =
        TWO_ISSUES.replace("### Issue #231:", "- [ ] " + firstCriterion + ".\n\n### Issue #231:");
    var description =
        "Issue #228 states '"
            + firstCriterion
            + "', and the acceptance criterion for annual-plan subscribers charged only in their renewal month is unmet.";
    assertEquals(
        description,
        only(LinkedIssueCitations.apply(
                responseOf(finding("high", "high", "Annual plans charged monthly", description)),
                issues,
                ENGLISH))
            .description());
  }

  @Test
  void aQuoteAttributedToTheLinkedIssuesIsHeldToThemButNotRenamed() {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "high",
                        "high",
                        "Annual plans charged monthly",
                        "Plans are billed every month, and the linked issues state 'refunds are"
                            + " instant'. The linked issues ask for 'Annual-plan subscribers are"
                            + " charged only in their renewal month'.")),
                TWO_ISSUES,
                ENGLISH));

    assertEquals(
        "Plans are billed every month. The linked issues ask for 'Annual-plan subscribers are"
            + " charged only in their renewal month'.",
        held.description());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Nothing implements the linked issues' 'Annual-plan subscribers are charged only in their"
            + " renewal month'.",
        "Implementing the linked issues' 'Annual-plan subscribers are charged only in their renewal"
            + " month' is left undone."
      })
  void anUnmetCriterionWordedAroundAnAffirmingVerbIsRaised(String description) {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(finding("low", "low", "Annual plans charged monthly", description)),
                TWO_ISSUES,
                ENGLISH));

    assertEquals("medium", held.risk());
    assertEquals("medium", held.confidence());
  }

  @Test
  void aMixedLanguagePairIsJudgedInTheCitationsLanguageWhateverTheSectionOrder() {
    var englishQuote =
        "As issues #113 e #228 exigem 'Each seller can publish at most 8 active listings'.";
    var portugueseQuote =
        "As issues #113 e #228 exigem 'Cada vendedor pode publicar no máximo 8 anúncios ativos'.";
    var portugueseFirst = mixedIssues(PT_113_BODY, EN_228_BODY);
    var englishFirst = mixedIssues(EN_228_BODY, PT_113_BODY);

    assertEquals(described(englishQuote, EN_228_ONLY), described(englishQuote, portugueseFirst));
    assertEquals(described(englishQuote, EN_228_ONLY), described(englishQuote, englishFirst));
    assertEquals(described(portugueseQuote, PT_113), described(portugueseQuote, portugueseFirst));
    assertEquals(described(portugueseQuote, PT_113), described(portugueseQuote, englishFirst));

    // "As" at the start is the English relative "as", so the sentence opens on another word.
    // "ignora" says the code goes against the criterion, which is what floors a matched citation.
    var unnamedEnglish =
        "O cadastro ignora as issues vinculadas: 'Each seller can publish at most 8 active"
            + " listings'.";
    var unnamedPortuguese =
        "O cadastro ignora as issues vinculadas: 'Cada vendedor pode publicar no máximo 8 anúncios"
            + " ativos'.";
    assertEquals(
        described(unnamedEnglish, EN_228_ONLY), described(unnamedEnglish, portugueseFirst));
    assertEquals(described(unnamedEnglish, EN_228_ONLY), described(unnamedEnglish, englishFirst));
    assertEquals(
        described(unnamedPortuguese, PT_113), described(unnamedPortuguese, portugueseFirst));
    assertEquals(described(unnamedPortuguese, PT_113), described(unnamedPortuguese, englishFirst));
    // The quote is the issue's criterion and the sentence does not say the code meets it, so the
    // finding is floored. A section read in the other issue's language would leave it low.
    assertJudgedUnmet(unnamedEnglish, EN_228_ONLY);
    assertJudgedUnmet(unnamedEnglish, portugueseFirst);
    assertJudgedUnmet(unnamedEnglish, englishFirst);
    assertJudgedUnmet(unnamedPortuguese, PT_113);
    assertJudgedUnmet(unnamedPortuguese, portugueseFirst);
    assertJudgedUnmet(unnamedPortuguese, englishFirst);
  }

  /** The citation was held to an issue in its language and read as unmet. */
  private static void assertJudgedUnmet(String description, String issues) {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(finding("low", "low", "Limite de anúncios ignorado", description)),
                issues,
                PT_BR));

    assertEquals("medium", held.risk());
    assertEquals("medium", held.confidence());
  }

  private static List<String> described(String description, String issues) {
    return LinkedIssueCitations.apply(
            responseOf(finding("low", "low", "Limite de anúncios ignorado", description)),
            issues,
            PT_BR)
        .findings()
        .stream()
        .map(ReviewResponse.Finding::description)
        .toList();
  }

  private static String mixedIssues(String first, String second) {
    return "Issues this pull request is linked to: #113, #228\n\n" + first + "\n" + second;
  }

  private static final String PT_113_BODY =
      """
      ### Issue #113: Limite de anúncios do marketplace
      Linked by: closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] Cada vendedor pode publicar no máximo 8 anúncios ativos.
      - [ ] Anúncios expiram após 30 dias sem renovação.
      """;

  private static final String EN_228_BODY =
      """
      ### Issue #228: Marketplace listing cap
      Acceptance criteria (from the issue):
      - [ ] Each seller can publish at most 8 active listings.
      """;

  private static final String EN_228_ONLY =
      """
      Issues this pull request is linked to: #228

      ### Issue #228: Marketplace listing cap
      Acceptance criteria (from the issue):
      - [ ] Each seller can publish at most 8 active listings.
      """;

  @Test
  void aQuoteAttributedToNumberedIssuesInThePluralIsJudged() {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "high",
                        "high",
                        "Charges run twice",
                        "Invoices are not checked, and issues #228 and #231 say 'refunds are"
                            + " instant'.")),
                TWO_ISSUES,
                ENGLISH));

    assertEquals("Invoices are not checked.", held.description());
  }

  @Test
  void aMentionAlreadyNamingTheNumberIsLeftAlone() {
    assertEquals(
        "the linked issue #228 and the linked issue (#228)",
        LinkedIssueCitations.named(
            "the linked issue #228 and the linked issue (#228)",
            List.of("#228"),
            false,
            LinkedIssueCitations.Posted.PROSE_LINE));
    assertEquals(
        "the linked issues say so",
        LinkedIssueCitations.named(
            "the linked issues say so",
            List.of("#228"),
            false,
            LinkedIssueCitations.Posted.PROSE_LINE));
  }

  @Test
  void aNullTitleOrDescriptionIsKeptNull() {
    var finding = finding("high", "high", "Linked issue left unnamed", null);

    var held = only(LinkedIssueCitations.apply(responseOf(finding), KOTLIN_228, ENGLISH));

    assertEquals("Linked issue #228 left unnamed", held.title());
    assertNull(held.description());
  }

  // No linked issue: nothing changes.

  @Test
  void nothingChangesWhenNoIssueIsLinked() {
    var response =
        responseOf(
            finding(
                "low",
                "low",
                "Acceptance criterion 'refunds' is not implemented",
                "The linked issue states: 'Refunds are instant'."));

    assertSame(response, LinkedIssueCitations.apply(response, "", ENGLISH));
    assertSame(response, LinkedIssueCitations.apply(response, null, ENGLISH));
    var gaps = List.of("The linked issue asks for 'refunds are instant'.");
    assertSame(gaps, LinkedIssueCitations.screenGaps(gaps, "", ENGLISH));
  }

  @Test
  void aResponseWithNoFindingsOrNothingToChangeIsReturnedAsIs() {
    var empty = responseOf();
    assertSame(empty, LinkedIssueCitations.apply(empty, KOTLIN_228, ENGLISH));

    var plain = responseOf(finding("high", "high", "Off-by-one", "The loop skips the last row."));
    assertSame(plain, LinkedIssueCitations.apply(plain, KOTLIN_228, ENGLISH));
    assertSame(List.of(), LinkedIssueCitations.screenGaps(List.of(), KOTLIN_228, ENGLISH));
  }

  // The Description vs. Implementation bullets.

  @Test
  void aLinkedIssueBulletWhoseCriterionTheIssueHoldsIsKept() {
    // go #247: the shortened criterion still reads as #225's.
    var gap =
        "Linked issue #225: POST /batches rejects requests with more than 1,000 orders with HTTP"
            + " 413 — no changed file declares such a limit in handleCreateBatches.";

    assertEquals(List.of(gap), LinkedIssueCitations.screenGaps(List.of(gap), GO_225, ENGLISH));
  }

  @Test
  void aLinkedIssueBulletWhoseCriterionTheIssueDoesNotHoldIsDropped() {
    var gap = "Linked issue #228: declined charges mark the subscriber past_due — not handled.";

    assertEquals(List.of(), LinkedIssueCitations.screenGaps(List.of(gap), KOTLIN_228, ENGLISH));
  }

  @Test
  void aLinkedIssueBulletQuotingItsCriterionIsHeldToTheQuote() {
    var held =
        "Linked issue #231: 'rejected with reason `negative`' — no changed file checks the sign.";
    var misquoted = "Linked issue #231: 'rejected with reason `stale`' — nothing rejects them.";

    assertEquals(
        List.of(held),
        LinkedIssueCitations.screenGaps(List.of(held, misquoted), TWO_ISSUES, ENGLISH));
  }

  @Test
  void aLinkedIssueBulletNamingAnIssueNotLinkedIsHeldToEveryIssue() {
    var gap = "Linked issue #5: annual-plan subscribers charged only in their renewal month.";

    assertEquals(List.of(gap), LinkedIssueCitations.screenGaps(List.of(gap), TWO_ISSUES, ENGLISH));
  }

  @Test
  void aLinkedIssueBulletTooShortToJudgeIsKept() {
    var gap = "Linked issue #228: refunds — missing.";

    assertEquals(List.of(gap), LinkedIssueCitations.screenGaps(List.of(gap), KOTLIN_228, ENGLISH));
  }

  @Test
  void anotherBulletLosesAnUnheldCitationAndNamesTheIssue() {
    var gaps =
        List.of(
            "The description promises past_due handling, and the linked issue asks for 'instant"
                + " refunds on decline'.",
            "The acceptance criterion for instant refunds is not met.");

    assertEquals(
        List.of("The description promises past_due handling."),
        LinkedIssueCitations.screenGaps(gaps, KOTLIN_228, ENGLISH));
  }

  @Test
  void anotherBulletMentioningTheLinkedIssueNamesItsNumber() {
    assertEquals(
        List.of("The description omits the linked issue #228's renewal month."),
        LinkedIssueCitations.screenGaps(
            List.of("The description omits the linked issue's renewal month."),
            KOTLIN_228,
            ENGLISH));
  }

  @Test
  void theCarryHoldsTheSummarysBulletsToTheIssue() {
    var carry = new DescriptionGapCarryover.Carry(List.of(), KOTLIN_228);
    var summary =
        ReviewResponse.Summary.builder()
            .descriptionGaps(
                List.of(
                    "Linked issue #228: declined charges mark the subscriber past_due — not handled.",
                    "Linked issue #228: annual-plan subscribers charged only in their renewal month —"
                        + " no renewal check."))
            .build();

    var gaps = carry.apply(summary).descriptionGaps();

    assertEquals(1, gaps.size());
    assertFalse(gaps.getFirst().contains("declined"));
  }

  /**
   * A linked-issue bullet whose criterion holds 130,000 single quotes that each open a passage
   * nothing closes. Each used to be read to the end of the line: 16,000 characters took 0.6
   * seconds.
   */
  @Test
  void quotesThatNeverCloseInACriterionAreReadOnce() {
    var gap = "Linked issue #228: annual-plan subscribers are charged" + " 'a".repeat(130_000);

    assertEquals(
        List.of(gap),
        assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            () -> LinkedIssueCitations.screenGaps(List.of(gap), KOTLIN_228, ENGLISH)));
  }

  @Test
  void citesLinkedIssueDetectsGroundedReferencesAndRejectsAbsentOrUnmatched() {
    // Names the issue's requirement without its words: the issue cannot be held to it.
    var unjudged =
        new Finding(
            RiskLevel.MEDIUM,
            "Billing.java",
            5,
            "The linked issue #228 requirement",
            "Annual-plan subscribers are charged early.",
            null,
            null);
    var inDescription =
        new Finding(
            RiskLevel.MEDIUM,
            "Billing.java",
            5,
            "Charges run early",
            "Violates issue #228's 'Annual-plan subscribers are charged only in their renewal"
                + " month'.",
            null,
            null);
    var unmatched =
        new Finding(
            RiskLevel.MEDIUM,
            "Billing.java",
            5,
            "Unrelated",
            "The linked issue #228 requires 'nonexistent criterion text'.",
            null,
            null);
    var plain = new Finding(RiskLevel.MEDIUM, "Billing.java", 5, null, "   ", null, null);

    assertFalse(LinkedIssueCitations.citesLinkedIssue(unjudged, TWO_ISSUES, ENGLISH));
    assertTrue(LinkedIssueCitations.citesLinkedIssue(inDescription, TWO_ISSUES, ENGLISH));
    var inTitle =
        new Finding(
            RiskLevel.MEDIUM,
            "Billing.java",
            5,
            "Violates issue #228's 'Annual-plan subscribers are charged only in their renewal"
                + " month'.",
            "The invoice job runs on the first of the month.",
            null,
            null);

    assertFalse(LinkedIssueCitations.citesLinkedIssue(unmatched, TWO_ISSUES, ENGLISH));
    assertTrue(LinkedIssueCitations.citesLinkedIssue(inTitle, TWO_ISSUES, ENGLISH));
    assertFalse(LinkedIssueCitations.citesLinkedIssue(plain, TWO_ISSUES, ENGLISH));
    assertFalse(LinkedIssueCitations.citesLinkedIssue(null, TWO_ISSUES, ENGLISH));
    assertFalse(LinkedIssueCitations.citesLinkedIssue(inDescription, null, ENGLISH));
    assertFalse(LinkedIssueCitations.citesLinkedIssue(inDescription, " ", ENGLISH));
    assertFalse(
        LinkedIssueCitations.citesLinkedIssue(inDescription, "no issue header here", ENGLISH));
  }

  // review.language: pt-BR (#1653): the finding's prose is Portuguese, the issue may be either.

  /** A Portuguese issue, as the linked-issue section renders it. */
  private static final String PT_113 =
      """
      Issues this pull request is linked to: #113

      ### Issue #113: Limite de anúncios do marketplace
      Linked by: closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] Cada vendedor pode publicar no máximo 8 anúncios ativos.
      - [ ] Anúncios expiram após 30 dias sem renovação.
      """;

  @ParameterizedTest
  @ValueSource(
      strings = {
        "A issue vinculada exige 'anúncios pagos ficam no topo da busca'.",
        "O critério de aceitação 'anúncios pagos ficam no topo da busca' não foi implementado.",
        "O crite\u0301rio de aceitac\u0327a\u0303o 'anúncios pagos ficam no topo da busca' não foi"
            + " implementado.",
        "Os critérios de aceite exigem 'anúncios pagos ficam no topo da busca'.",
        "O critério da issue exige 'anúncios pagos ficam no topo da busca'.",
        "O critério de aceitação de destaque pago para lojas premium não foi atendido."
      })
  void aPortugueseFindingRestingOnACriterionTheIssueDoesNotHoldIsDropped(String description) {
    var response = responseOf(finding("low", "low", "Destaque pago ausente", description));

    assertTrue(
        LinkedIssueCitations.apply(response, PT_113, PT_BR).findings().isEmpty(), description);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "O cadastro aceita o nono anúncio, mas a issue vinculada exige 'no máximo 8 anúncios"
            + " ativos'.",
        "O critério de aceitação 'no máximo 8 anúncios ativos' não é aplicado no cadastro.",
        "O código não atende à issue vinculada: 'no máximo 8 anúncios ativos'.",
        "O cadastro não limita os anúncios, o que a issue vinculada exige: 'no máximo 8 anúncios"
            + " ativos'.",
        "O critério de aceitação de no máximo 8 anúncios ativos por vendedor não foi atendido.",
        "O crite\u0301rio de aceitac\u0327a\u0303o de no máximo 8 anúncios ativos por vendedor n\u0061\u0303o"
            + " foi atendido."
      })
  void aPortugueseFindingReportingAnUnmetCriterionIsRaisedOntoAThread(String description) {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(finding("low", "low", "Limite de anúncios ignorado", description)),
                PT_113,
                PT_BR));

    assertEquals("medium", held.risk(), description);
    assertEquals("medium", held.confidence(), description);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "O limite atende à issue vinculada #113: 'no máximo 8 anúncios ativos'.",
        "O cadastro recusa o nono anúncio, como a issue vinculada #113 exige: 'no máximo 8"
            + " anúncios ativos'.",
        "O cadastro recusa o nono anúncio, de acordo com o critério de aceitação 'no máximo 8"
            + " anúncios ativos'.",
        "A issue vinculada #113 'no máximo 8 anúncios ativos' é atendida pelo cadastro."
      })
  void aPortugueseFindingSayingTheCodeMeetsACriterionIsNotRaised(String description) {
    var finding = finding("low", "low", "Comentário desatualizado", description);

    assertSame(finding, only(LinkedIssueCitations.apply(responseOf(finding), PT_113, PT_BR)));
  }

  @Test
  void aPortugueseCitationJoinedBySubordinatorLosesOnlyItsClause() {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "high",
                        "high",
                        "Limite de anúncios ignorado",
                        "O cadastro aceita o nono anúncio porque a issue vinculada exige"
                            + " 'anúncios pagos ficam no topo'. O teto nunca é lido.")),
                PT_113,
                PT_BR));

    assertEquals("O cadastro aceita o nono anúncio. O teto nunca é lido.", held.description());
  }

  @Test
  void aPortugueseNamedCriterionEndsAtItsContrastiveConjunction() {
    // "mas" ends the clause naming the criterion, so the words after it are not judged with it.
    var description =
        "Falta o critério de aceitação de no máximo 8 anúncios ativos por vendedor mas o cadastro"
            + " grava destaque pago premium automático.";
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(finding("low", "low", "Limite de anúncios ignorado", description)),
                PT_113,
                PT_BR));

    assertEquals(description, held.description());
    assertEquals("medium", held.confidence());
  }

  @Test
  void thePortugueseLinkedIssueNamesItsNumber() {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "low",
                        "Limite de anúncios ignorado",
                        "O teto de anúncios descrito na issue vinculada nunca é lido.")),
                PT_113,
                PT_BR));

    assertEquals(
        "O teto de anúncios descrito na issue vinculada #113 nunca é lido.", held.description());
  }

  @Test
  void anEnglishFindingIsNotReadAsAffirmingByAPortugueseVerbStem() {
    // "implementation" is not "implementa": the code still goes against the criterion.
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "low",
                        "Annual subscribers are charged monthly",
                        "The implementation charges every subscriber monthly while the linked"
                            + " issue #228 states 'Annual-plan subscribers are charged only in"
                            + " their renewal month'.")),
                KOTLIN_228,
                PT_BR));

    assertEquals("medium", held.risk());
    assertEquals("medium", held.confidence());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Corrige a issue relacionada ao cache de sessão.",
        "A issue vinculada ao cache de sessão.",
        "A issue linkada ao cache de sessão.",
        "As issues vinculadas no cache de sessão.",
        "A issue associada à fila de e-mails 'reenvia tudo' continua aberta.",
        "Trata a issue ligada com o importador antigo.",
        "A issue ligada no cache de sessão.",
        "A issue relacionada na documentação continua aberta.",
        "Trata a issue associada em produção.",
        "A issue ligada nos registros antigos.",
        "A issue relacionada nas notas de versão.",
        "A issue ligada naquele bug anterior.",
        "A issue vinculada àquele relatório.",
        "A issue relacionada desses registros.",
        "A issue linkada neste documento.",
        "A issue associada da fila.",
        "A issue associada de usuários externos.",
        "A issue ligada a esse bug.",
        "A issue ligada num bug antigo foi resolvida.",
        "A issue vinculada numa fila antiga.",
        "A issue relacionada nuns registros.",
        "A issue linkada numas notas.",
        "A issue associada dum relatório.",
        "A issue ligada duma fila.",
        "A issue vinculada duns registros.",
        "A issue relacionada dumas notas.",
        "A issue ligada pro parser antigo continua aberta.",
        "A issue vinculada pra fila antiga.",
        "A issue relacionada pras notas.",
        "A issue linkada pros registros."
      })
  void aPortugueseIssueRelatedToSomethingElseIsNotTheLinkedOne(String description) {
    var finding = finding("low", "low", "Cache de sessão", description);

    assertSame(finding, only(LinkedIssueCitations.apply(responseOf(finding), PT_113, PT_BR)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"ligada", "linkada", "vinculada"})
  void aPortugueseIssueWithNoComplementIsTheLinkedOne(String participle) {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "low",
                        "Limite de anúncios ignorado",
                        "O teto de anúncios descrito na issue " + participle + " nunca é lido.")),
                PT_113,
                PT_BR));

    assertEquals(
        "O teto de anúncios descrito na issue " + participle + " #113 nunca é lido.",
        held.description());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "O teto de anúncios descrito na issue vinculada de novo nunca é lido.",
        "O teto de anúncios descrito na issue ligada novamente nunca é lido."
      })
  void aPortugueseIssueFollowedByAnAdverbIsTheLinkedOne(String description) {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(finding("low", "low", "Limite de anúncios ignorado", description)),
                PT_113,
                PT_BR));

    assertEquals(
        description
            .replace("issue vinculada ", "issue vinculada #113 ")
            .replace("issue ligada ", "issue ligada #113 "),
        held.description());
  }

  @Test
  void anEnglishNamedCriterionKeepsItsShortWords() {
    // "OS" and "DoS" are content words in English, not Portuguese articles.
    var issue =
        """
        Issues this pull request is linked to: #7

        ### Issue #7: Hardening
        Acceptance criteria (from the issue):
        - [ ] The OS image survives a DoS flood.
        """;
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "low",
                        "Image hardening",
                        "The acceptance criterion for OS DoS is unmet.")),
                issue,
                PT_BR));

    assertEquals("medium", held.confidence());
  }

  // A citation is judged only against an issue written in its language (L3-B0-01).

  /** An English issue, as a pt-BR repository's issues often are. */
  private static final String EN_113 =
      """
      Issues this pull request is linked to: #113

      ### Issue #113: Marketplace listing cap
      Acceptance criteria (from the issue):
      - [ ] Each seller can publish at most 8 active listings.
      """;

  @ParameterizedTest
  @ValueSource(
      strings = {
        "O critério de aceitação de no máximo 8 anúncios ativos por vendedor não foi atendido.",
        "A issue vinculada exige 'cada vendedor publica no máximo 8 anúncios ativos'.",
        "O cadastro aceita o nono anúncio porque o critério de aceitação 'cada vendedor publica no"
            + " máximo 8 anúncios' não é lido.",
        // A cue that names the issue by number is in no language: the text around it is.
        "A issue #113 exige 'cada vendedor publica no máximo 8 anúncios ativos'."
      })
  void aPortugueseCitationOfAnEnglishIssueIsNotJudged(String description) {
    var finding = finding("low", "low", "Limite de anúncios ignorado", description);

    var held = only(LinkedIssueCitations.apply(responseOf(finding), EN_113, PT_BR));

    assertEquals(
        description.replace("issue vinculada", "issue vinculada #113"), held.description());
    assertEquals("low", held.confidence());
  }

  @Test
  void anEnglishCitationOfAPortugueseIssueIsNotJudged() {
    var description = "The linked issue #113 requires 'each seller lists at most 8 ads'.";
    var finding = finding("low", "low", "Listing cap ignored", description);

    assertSame(finding, only(LinkedIssueCitations.apply(responseOf(finding), PT_113, PT_BR)));
  }

  @Test
  void aPortugueseLinkedIssueGapOfAnEnglishIssueIsKept() {
    var gap =
        "Linked issue #113: limitar a 8 anúncios por vendedor — nenhum arquivo implementa o"
            + " limite.";

    assertEquals(List.of(gap), LinkedIssueCitations.screenGaps(List.of(gap), EN_113, PT_BR));
  }

  @Test
  void aPortugueseLinkedIssueGapOfAPortugueseIssueIsStillJudged() {
    var gap =
        "Linked issue #113: destacar anúncios pagos de lojas premium — nenhum arquivo implementa"
            + " o destaque.";

    assertEquals(List.of(), LinkedIssueCitations.screenGaps(List.of(gap), PT_113, PT_BR));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Cada vendedor pode publicar no máximo 8 anúncios ativos, e o cadastro não deve aceitar o"
            + " nono.",
        "O cadastro não deve aceitar o nono anúncio quando o vendedor já tem 8."
      })
  void portugueseIsToldByItsFunctionWords(String text) {
    assertEquals(ProseLanguage.PORTUGUESE, ProseLanguage.of(text), text);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Each seller can publish at most 8 active listings.",
        "See example.com for the para and SEM notes.",
        "The café menu and the résumé page are naïve.",
        "Guard the listing endpoint against DoS. Reported by José.",
        "Follow the dos and don'ts of the café queue.",
        "The café-style queue keeps the dos list and the DAS and UMA flags.",
        "Cada"
      })
  void englishOrTooLittleIsNotPortuguese(String text) {
    assertNotSame(ProseLanguage.PORTUGUESE, ProseLanguage.of(text), text);
  }

  @Test
  void languageDetectionReadsALongTextOnce() {
    var text = new CountedText("Each seller can publish at most 8 active listings. ".repeat(5_000));

    assertEquals(ProseLanguage.ENGLISH, ProseLanguage.of(text));
    assertTrue(text.reads[0] <= text.length() * 2L, "Input reads: " + text.reads[0]);
  }

  // A clause cut ending at a conjunction keeps the space before it (L3-B0-02).

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The cap is never read and the acceptance criterion for paid featuring of premium stores"
            + " but the cache grows.|The cap is never read but the cache grows.",
        "O teto nunca é lido e o critério de aceitação de destaque pago para lojas premium mas o"
            + " cache cresce.|O teto nunca é lido mas o cache cresce."
      })
  void aClauseCutAtAConjunctionKeepsTheSpaceBeforeIt(String pair) {
    var parts = pair.split("\\|");
    var portuguese = parts[0].startsWith("O ");

    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(finding("low", "low", "Cap", parts[0])),
                portuguese ? PT_113 : KOTLIN_228,
                portuguese ? PT_BR : ENGLISH));

    assertEquals(parts[1], held.description());
  }

  @Test
  void manyPortugueseClauseEndsAreReadInLinearTime() {
    var text = "critérios de aceite mas ".repeat(10_000);
    var finding = finding("low", "low", "Limite", text);

    var held =
        assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            () -> only(LinkedIssueCitations.apply(responseOf(finding), PT_113, PT_BR)));

    assertSame(finding, held);
  }

  @Test
  void cuesRightAfterAQuestionMarkAreReadInLinearTime() {
    var text = "?acceptance criterion zz".repeat(8_000);
    var finding = finding("low", "low", "Limite", text);

    var held =
        assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            () -> only(LinkedIssueCitations.apply(responseOf(finding), KOTLIN_228, PT_BR)));

    assertSame(finding, held);
  }

  // An English citation in a pt-BR review keeps the English rules (L3-V1-04).

  @ParameterizedTest
  @ValueSource(strings = {ENGLISH, PT_BR})
  void anEnglishCitationIsNotCutAtAPortugueseJoiner(String language) {
    // "e" is an exception variable here, not the Portuguese "and": the whole sentence goes.
    var finding =
        finding(
            "low",
            "low",
            "Wrapped error",
            "The handler rethrows e when the linked issue's 'refunds are instant' criterion asks"
                + " for a wrapped error.");

    assertTrue(
        LinkedIssueCitations.apply(responseOf(finding), KOTLIN_228, language).findings().isEmpty());
  }

  // The criterion's own language decides whether it is judged (L3-V1-02).

  @Test
  void anEnglishCriterionNamingAMixedPairIsJudgedAgainstTheEnglishIssue() {
    var missing =
        "Linked issue #113 and #228: 'Each seller can publish at most 8 draft listings.' — nenhum"
            + " arquivo implementa isso.";
    var present =
        "Linked issue #113 and #228: 'Each seller can publish at most 8 active listings.' — nenhum"
            + " arquivo implementa isso.";
    var portugueseFirst = mixedIssues(PT_113_BODY, EN_228_BODY);
    var englishFirst = mixedIssues(EN_228_BODY, PT_113_BODY);

    assertEquals(
        List.of(), LinkedIssueCitations.screenGaps(List.of(missing), portugueseFirst, PT_BR));
    assertEquals(List.of(), LinkedIssueCitations.screenGaps(List.of(missing), englishFirst, PT_BR));
    assertEquals(
        List.of(present),
        LinkedIssueCitations.screenGaps(List.of(present), portugueseFirst, PT_BR));
    assertEquals(
        List.of(present), LinkedIssueCitations.screenGaps(List.of(present), englishFirst, PT_BR));
  }

  @Test
  void aCriterionNamingNoLinkedIssueIsKeptWhenItsLanguageDiffers() {
    var english =
        "Linked issue #999: 'Each seller can publish at most 8 active listings.' — the listing"
            + " code does not show this cap.";
    var portuguese =
        "Linked issue #999: destacar anúncios pagos de lojas premium — nenhum arquivo implementa"
            + " o destaque.";

    assertEquals(
        List.of(english), LinkedIssueCitations.screenGaps(List.of(english), PT_113, PT_BR));
    assertEquals(List.of(), LinkedIssueCitations.screenGaps(List.of(portuguese), PT_113, PT_BR));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Linked issue #113: 'paid listings stay at the top of the search' — nenhum arquivo"
            + " implementa isso, e não há teste quando o cadastro está aberto.",
        "Linked issue #113: paid listings stay at the top of the search — nenhum arquivo"
            + " implementa isso, e não há teste quando o cadastro está aberto."
      })
  void anEnglishCriterionInAPortugueseGapIsJudgedAgainstAnEnglishIssue(String gap) {
    // The evidence reads as Portuguese on its own (five markers to the criterion's three), so
    // only reading the criterion's language first, not the whole bullet's, judges it.
    assertEquals(List.of(), LinkedIssueCitations.screenGaps(List.of(gap), EN_113, PT_BR));
  }

  @Test
  void anEnglishQuoteAfterAPortugueseCueIsJudgedAgainstAnEnglishIssue() {
    var finding =
        finding(
            "low",
            "low",
            "Destaque",
            "A issue vinculada exige 'paid listings stay at the top of the search', e o código não"
                + " faz isso.");

    assertTrue(LinkedIssueCitations.apply(responseOf(finding), EN_113, PT_BR).findings().isEmpty());
  }

  @Test
  void anEnglishReviewReadsNoPortugueseCue() {
    // With the default setting the Portuguese cue is ordinary text, as before #1653.
    var description = "A issue vinculada exige 'anúncios pagos ficam no topo da busca'.";
    var finding = finding("low", "low", "Destaque", description);

    assertSame(finding, only(LinkedIssueCitations.apply(responseOf(finding), PT_113, ENGLISH)));
  }

  @Test
  void twoEnglishCitationsInOneSentenceOfAPortugueseReviewKeepTheEnglishRules() {
    // The sentence's language is read once for both cues.
    var description =
        "The linked issue #228 requires 'Annual-plan subscribers are charged only in their renewal"
            + " month' and the linked issue requires 'refunds are instant', which the code ignores.";
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(finding("low", "low", "Billing", description)), KOTLIN_228, PT_BR));

    assertEquals(
        "The linked issue #228 requires 'Annual-plan subscribers are charged only in their renewal"
            + " month', which the code ignores.",
        held.description());
  }

  @Test
  void aPortugueseNamedCriterionEndsAtTheEarlierOfACommaAndAConjunction() {
    // The comma comes first, so "mas" further on does not end the clause.
    var description =
        "Falta o critério de aceitação de no máximo 8 anúncios ativos por vendedor, mas o cadastro"
            + " segue aberto.";
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(finding("low", "low", "Limite", description)), PT_113, PT_BR));

    assertEquals(description, held.description());
    assertEquals("medium", held.confidence());
  }

  /**
   * #1667: a gap's citation is cut at sentence and clause ends outside its code spans, so a span
   * goes whole with the cut or stays whole, in English and in Portuguese.
   */
  @Test
  void aGapCitationCutTakesACodeSpanWhole() {
    assertEquals(
        List.of("Uses `Client` now."),
        LinkedIssueCitations.screenGaps(
            List.of(
                "Adds `a. Then` the linked issue asks for 'refunds are instant everywhere'. Uses"
                    + " `Client` now."),
            KOTLIN_228,
            ENGLISH));
    assertEquals(
        List.of("Usa `Client` agora."),
        LinkedIssueCitations.screenGaps(
            List.of(
                "Adiciona `a. Então` a issue vinculada exige 'reembolsos são instantâneos'. Usa"
                    + " `Client` agora."),
            PT_113,
            PT_BR));
  }

  /**
   * #1667: a finding's citation clause is cut from its joiner to a clause end outside its code
   * spans, so no half span is left to pair with a later one, in English and in Portuguese.
   */
  @Test
  void aFindingCitationCutTakesACodeSpanWhole() {
    var english =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "low",
                        "Retries reads",
                        "Retries reads, `then, now` the linked issue asks for 'refunds are instant"
                            + " everywhere' in `Client, Pool` now. It reads `Cache` twice.")),
                KOTLIN_228,
                ENGLISH));
    var portuguese =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "low",
                        "Repete leituras",
                        "Repete leituras, `então, agora` a issue vinculada exige 'reembolsos são"
                            + " instantâneos' em `Client, Pool` agora. Lê `Cache` duas vezes.")),
                PT_113,
                PT_BR));

    assertEquals("Retries reads. It reads `Cache` twice.", english.description());
    assertEquals("Repete leituras. Lê `Cache` duas vezes.", portuguese.description());
  }

  /** A Portuguese conjunction after the clause's end does not end the clause cut before it. */
  @Test
  void aPortugueseConjunctionPastTheClauseEndLeavesTheCutAtThatEnd() {
    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "low",
                        "Repete leituras",
                        "Repete leituras e a issue vinculada exige 'reembolsos são instantâneos'."
                            + " Mas lê `Cache` duas vezes.")),
                PT_113,
                PT_BR));

    assertEquals("Repete leituras. Mas lê `Cache` duas vezes.", held.description());
  }

  /**
   * #1667: a citation's sentence ends at a mark outside its code spans, and a Portuguese clause at
   * a conjunction outside them, so the span after the citation goes whole with the cut.
   */
  @Test
  void aCitationCutEndsOutsideTheCodeSpanAfterIt() {
    var english =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "low",
                        "Charges twice",
                        "Charges twice. The linked issue asks for 'refunds are instant"
                            + " everywhere' in `a. b` now. It reads `Cache` twice.")),
                KOTLIN_228,
                ENGLISH));
    var portuguese =
        only(
            LinkedIssueCitations.apply(
                responseOf(
                    finding(
                        "low",
                        "low",
                        "Repete leituras",
                        "Repete leituras e a issue vinculada exige 'reembolsos são instantâneos'"
                            + " em `mas x` agora. Lê `Cache` duas vezes.")),
                PT_113,
                PT_BR));

    assertEquals("Charges twice. It reads `Cache` twice.", english.description());
    assertEquals("Repete leituras. Lê `Cache` duas vezes.", portuguese.description());
  }

  /**
   * #1667: whether a finding says the code meets a criterion is read over its sentence as code
   * spans bound it: a period inside a span ends nothing, so "implements `x. y` the criterion" is
   * the code meeting it, and "is met `a. b` not by retries" is not.
   */
  @Test
  void whetherACitationIsAffirmedIsReadOverTheSentenceItsSpansBound() {
    var implementing =
        finding(
            "low",
            "low",
            "Renewal month",
            "It implements `x. y` the linked issue's criterion 'Annual-plan subscribers are charged"
                + " only in their renewal month'.");
    var implementingPortuguese =
        finding(
            "low",
            "low",
            "Limite de anúncios",
            "Implementa `x. y` o critério 'no máximo 8 anúncios ativos'.");
    var notByRetries =
        finding(
            "low",
            "low",
            "Renewal month",
            "The linked issue's criterion 'Annual-plan subscribers are charged only in their"
                + " renewal month' is met `a. b` not by retries.");

    var kept = only(LinkedIssueCitations.apply(responseOf(implementing), KOTLIN_228, ENGLISH));
    assertEquals("low", kept.risk());
    assertEquals("low", kept.confidence());
    var keptPortuguese =
        only(LinkedIssueCitations.apply(responseOf(implementingPortuguese), PT_113, PT_BR));
    assertEquals("low", keptPortuguese.risk());
    assertEquals("low", keptPortuguese.confidence());
    var raised = only(LinkedIssueCitations.apply(responseOf(notByRetries), KOTLIN_228, ENGLISH));
    assertEquals("medium", raised.risk());
    assertEquals("medium", raised.confidence());
  }

  /**
   * #1667: a citation that starts inside a code span of a text as it is posted is code, not prose:
   * it is not cut, drops nothing and raises nothing, in a description or a gap, in either review
   * language.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Calls `retry( twice. The linked issue asks for 'refunds are instant everywhere'. Uses"
            + " `Client` now.",
        "Uses a ` here. The linked issue asks for 'refunds are instant everywhere'. Then `foo"
            + " stays."
      })
  void aCitationInsideACodeSpanIsLeftAsItIs(String text) {
    var finding = finding("low", "low", "Retries", text);

    for (var language : List.of(ENGLISH, PT_BR)) {
      assertSame(
          finding, only(LinkedIssueCitations.apply(responseOf(finding), KOTLIN_228, language)));
      assertEquals(
          List.of(text), LinkedIssueCitations.screenGaps(List.of(text), KOTLIN_228, language));
    }
  }

  /** #1667: a Portuguese citation inside a code span of a Portuguese issue is left as code too. */
  @Test
  void aPortugueseCitationInsideACodeSpanIsLeftAsItIs() {
    var text =
        "Usa um ` aqui. A issue vinculada exige 'reembolsos são instantâneos'. Depois `foo fica.";
    var finding = finding("low", "low", "Repete", text);

    assertSame(finding, only(LinkedIssueCitations.apply(responseOf(finding), PT_113, PT_BR)));
    assertEquals(List.of(text), LinkedIssueCitations.screenGaps(List.of(text), PT_113, PT_BR));
  }

  /**
   * #1667: a description is posted as a block, where a span never crosses a line break, so a
   * citation on a line of its own is prose and is cut; a gap is posted on one line, where the span
   * runs across the break, so it is left as code.
   */
  @ParameterizedTest
  @ValueSource(strings = {"\n", "\n\n"})
  void aCitationAfterALineBreakIsReadAsTheTextIsPosted(String lineBreak) {
    var text =
        "Calls `retry( twice."
            + lineBreak
            + "The linked issue asks for 'refunds are instant everywhere'."
            + lineBreak
            + "Uses `Client` now.";

    var held =
        only(
            LinkedIssueCitations.apply(
                responseOf(finding("low", "low", "Retries", text)), KOTLIN_228, ENGLISH));

    assertEquals("Calls `retry( twice." + lineBreak + "Uses `Client` now.", held.description());
    assertEquals(
        List.of(text), LinkedIssueCitations.screenGaps(List.of(text), KOTLIN_228, ENGLISH));
  }

  /**
   * #1667: a title is posted with every backtick escaped, so it holds no code span, and a
   * backticked citation in it is cut like any other.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "`The linked issue asks for 'refunds are instant everywhere'`",
        "Calls `retry( - the linked issue asks for 'refunds are instant everywhere' `"
      })
  void aBacktickedCitationInATitleIsCut(String title) {
    var response = responseOf(finding("low", "low", title, "Retries twice."));

    assertTrue(LinkedIssueCitations.apply(response, KOTLIN_228, ENGLISH).findings().isEmpty());
  }

  /** #1667: a backticked citation the issue holds grounds a title, which holds no code span. */
  @Test
  void aBacktickedCitationTheIssueHoldsGroundsATitle() {
    var finding =
        new Finding(
            RiskLevel.MEDIUM,
            "Billing.java",
            5,
            "`The linked issue asks for 'Annual-plan subscribers are charged only in their renewal"
                + " month'`",
            "Charges every month.",
            null,
            null);

    assertTrue(LinkedIssueCitations.citesLinkedIssue(finding, KOTLIN_228, ENGLISH));
  }

  /** #1667: a comma inside a code span is code, so it opens no clause of its own. */
  @Test
  void aCommaInsideACodeSpanBreaksNoClauseOfTheAffirmation() {
    var finding =
        finding(
            "low",
            "low",
            "Renewal month",
            "It implements `x, y` the linked issue's criterion 'Annual-plan subscribers are charged"
                + " only in their renewal month'.");

    var held = only(LinkedIssueCitations.apply(responseOf(finding), KOTLIN_228, ENGLISH));
    var tailed =
        finding(
            "low",
            "low",
            "Renewal month",
            "The linked issue's criterion 'Annual-plan subscribers are charged only in their"
                + " renewal month' is met by `run, x` and never by retries.");
    var raised = only(LinkedIssueCitations.apply(responseOf(tailed), KOTLIN_228, ENGLISH));

    assertEquals("low", held.risk());
    assertEquals("low", held.confidence());
    assertEquals("medium", raised.risk());
    assertEquals("medium", raised.confidence());
  }

  /** A word inside a code span is code: it neither meets a criterion nor undoes a meeting. */
  @Test
  void aWordInsideACodeSpanNeitherAffirmsNorViolates() {
    var codedAffirm =
        finding(
            "low",
            "low",
            "Renewal month",
            "It `matches` the linked issue's criterion " + RENEWAL_MONTH + ".");
    var codedViolation =
        finding(
            "low",
            "low",
            "Renewal month",
            "It matches the linked issue's criterion "
                + RENEWAL_MONTH
                + " despite `not` being ready.");

    var unmet = only(LinkedIssueCitations.apply(responseOf(codedAffirm), KOTLIN_228, ENGLISH));
    var met = only(LinkedIssueCitations.apply(responseOf(codedViolation), KOTLIN_228, ENGLISH));

    assertEquals("medium", unmet.risk());
    assertEquals("low", met.risk());
  }

  /** The renewal-month criterion of #228, quoted. */
  private static final String RENEWAL_MONTH =
      "'Annual-plan subscribers are charged only in their renewal month'";

  /**
   * #1667: a description is read with the spans it is posted with, one line at a time, when its
   * citation is judged: a backtick a line break leaves alone opens no span, so the comma after it
   * ends the clause and "implements" is not read with the citation.
   */
  @Test
  void aDescriptionCitationIsJudgedWithTheSpansOfItsLines() {
    var finding =
        finding(
            "low",
            "low",
            "Renewal month",
            "It implements `x\nwhich, y` the linked issue's criterion " + RENEWAL_MONTH + ".");

    var held = only(LinkedIssueCitations.apply(responseOf(finding), KOTLIN_228, ENGLISH));

    assertEquals("medium", held.risk());
  }

  /** #1667: "the linked issue" on a line no span covers is named in a description. */
  @Test
  void aDescriptionNamesTheIssueOutsideTheSpansOfItsLines() {
    var finding =
        finding(
            "low",
            "low",
            "Retries",
            "Calls `retry( twice.\nSee the linked issue for details.\nUses `x` now.");

    var held = only(LinkedIssueCitations.apply(responseOf(finding), KOTLIN_228, ENGLISH));

    assertEquals(
        "Calls `retry( twice.\nSee the linked issue #228 for details.\nUses `x` now.",
        held.description());
  }

  /** #1667: a title holds no span, so "the linked issue" in backticks is named there too. */
  @Test
  void aTitleNamesTheIssueInsideItsBackticks() {
    var finding = finding("low", "low", "Per `the linked issue` wording", "Retries twice.");

    var held = only(LinkedIssueCitations.apply(responseOf(finding), KOTLIN_228, ENGLISH));

    assertEquals("Per `the linked issue #228` wording", held.title());
  }

  /**
   * #1667: a title holds no span, so its citation is judged with the comma between its backticks
   * ending the clause, and "implements" is not read with the citation.
   */
  @Test
  void aTitleCitationIsJudgedWithNoSpans() {
    var finding =
        finding(
            "low",
            "low",
            "It implements `x, y` the linked issue's criterion " + RENEWAL_MONTH,
            "Retries twice.");

    var held = only(LinkedIssueCitations.apply(responseOf(finding), KOTLIN_228, ENGLISH));

    assertEquals("medium", held.risk());
  }

  /** #1667: a description citation on a line no span covers grounds the finding. */
  @Test
  void aDescriptionCitationOutsideTheSpansOfItsLinesGroundsTheFinding() {
    var finding =
        new Finding(
            RiskLevel.MEDIUM,
            "Billing.java",
            5,
            "Retries",
            "Calls `retry( twice.\nThe linked issue asks for " + RENEWAL_MONTH + ".\nUses `x` now.",
            null,
            null);

    assertTrue(LinkedIssueCitations.citesLinkedIssue(finding, KOTLIN_228, ENGLISH));
  }
}
