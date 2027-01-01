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
package dev.thiagogonzaga.thrillhousebot.review.ai;

import static dev.thiagogonzaga.thrillhousebot.review.ai.AiResults.aiNoContent;
import static dev.thiagogonzaga.thrillhousebot.review.ai.AiResults.aiOk;
import static dev.thiagogonzaga.thrillhousebot.review.ai.AiResults.aiTruncated;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.langchain4j.exception.HttpException;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.service.Result;
import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.review.BlockingStrictness;
import dev.thiagogonzaga.thrillhousebot.review.Finding;
import dev.thiagogonzaga.thrillhousebot.review.ReviewDimensionRouter;
import dev.thiagogonzaga.thrillhousebot.review.SuggestionFormatter;
import dev.thiagogonzaga.thrillhousebot.review.VerificationCoverage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

class FindingVerificationServiceTest {

  /** The review's ledger key, as {@link ReviewTokenLedger#keyFor} would produce it. */
  private static final long SESSION = 42L;

  @Mock private FindingVerifier verifier;

  @Mock private ThrillhouseConfig config;

  @Mock private ThrillhouseConfig.ReviewConfig reviewConfig;

  @Mock private ReviewTokenLedger tokenLedger;

  private FindingVerificationService service;

  @BeforeEach
  void setUp() {
    MockitoAnnotations.openMocks(this);
    when(config.review()).thenReturn(reviewConfig);
    when(reviewConfig.verifierEnabled()).thenReturn(true);
    service = serviceWith(tokenLedger);
  }

  /** Swaps in a real, opened ledger so a test can observe the spend the service records. */
  private ReviewTokenLedger realLedger(long ceiling) {
    when(reviewConfig.maxTokensPerReview()).thenReturn(ceiling);
    var ledger = new ReviewTokenLedger(config);
    ledger.open(SESSION);
    service = serviceWith(ledger);
    return ledger;
  }

  private FindingVerificationService serviceWith(ReviewTokenLedger ledger) {
    var mapper = TestMappers.strict();
    return new FindingVerificationService(
        KeyEchoingVerifier.around(verifier),
        config,
        mapper,
        ledger,
        new TruncatedResponseSalvager(mapper),
        TestResponseCaps.defaults());
  }

  private static Result<String> aiOkWithUsage(String text, int inputTokens, int outputTokens) {
    return Result.<String>builder()
        .content(text)
        .finishReason(FinishReason.STOP)
        .tokenUsage(new TokenUsage(inputTokens, outputTokens))
        .build();
  }

  private static Result<String> aiTruncatedWithUsage(
      String partialText, int inputTokens, int outputTokens) {
    return Result.<String>builder()
        .content(partialText)
        .finishReason(FinishReason.LENGTH)
        .tokenUsage(new TokenUsage(inputTokens, outputTokens))
        .build();
  }

  private static ReviewResponse.Finding finding(String risk, String confidence, String title) {
    return ReviewResponse.Finding.builder()
        .risk(risk)
        .confidence(confidence)
        .file("src/Main.java")
        .line(10)
        .title(title)
        .description("desc")
        .suggestionOld("old")
        .suggestionNew("new")
        .build();
  }

  private static ReviewResponse response(ReviewResponse.Finding... findings) {
    return ReviewResponse.builder()
        .findings(List.of(findings))
        .summary(
            ReviewResponse.Summary.builder()
                .totalFindings(findings.length)
                .overallAssessment("assessment")
                .prPurpose("purpose")
                .descriptionGaps(List.of("gap"))
                .build())
        .build();
  }

  /**
   * #885: the fail-open contract, spelled out rather than delegated to the code under test — every
   * finding the reviewer raised is still there, at its risk, anchor and suggestion, but a high
   * confidence is capped at medium and the description ends with the unverified note.
   */
  private static void assertKeptUnscreened(ReviewResponse original, ReviewResponse result) {
    assertEquals(original.findings().size(), result.findings().size());
    for (var i = 0; i < original.findings().size(); i++) {
      var raised = original.findings().get(i);
      var kept = result.findings().get(i);
      assertEquals(raised.risk(), kept.risk());
      assertEquals(
          "high".equals(raised.confidence()) || raised.confidence() == null
              ? "medium"
              : raised.confidence(),
          kept.confidence());
      assertEquals(raised.file(), kept.file());
      assertEquals(raised.line(), kept.line());
      assertEquals(raised.title(), kept.title());
      assertEquals(
          raised.description() + "\n\n" + FindingVerificationService.UNVERIFIED_NOTE,
          kept.description());
      assertEquals(raised.suggestionOld(), kept.suggestionOld());
      assertEquals(raised.suggestionNew(), kept.suggestionNew());
    }
    assertEquals(original.previousFindingsStatus(), result.previousFindingsStatus());
    // Nothing dropped, so the finding total stands; apply() recounts the per-risk counts from the
    // kept set, which the cap never moves.
    assertEquals(original.summary().totalFindings(), result.summary().totalFindings());
  }

  @Test
  void anUnscreenedFindingIsCappedAtMediumAndSaysSoInItsOwnText() {
    // #885: a finding no verdict screened keeps its risk, anchor and placement, but can no longer
    // request changes on its own under the default mode, and its own text says why.
    var raised = finding("critical", "high", "Unscreened");

    var kept = FindingVerificationService.markUnscreened(raised);

    assertEquals("critical", kept.risk());
    assertEquals("medium", kept.confidence());
    assertEquals("desc\n\n" + FindingVerificationService.UNVERIFIED_NOTE, kept.description());
    var published = Finding.fromAiResponse(kept);
    assertTrue(published.postsInline());
    assertFalse(BlockingStrictness.BALANCED.isBlocking(published));
    assertFalse(BlockingStrictness.LENIENT.isBlocking(published));
    // STRICT blocks on severity regardless of confidence, and the cap does not override that.
    assertTrue(BlockingStrictness.STRICT.isBlocking(published));
    assertTrue(BlockingStrictness.BALANCED.isBlocking(Finding.fromAiResponse(raised)));
  }

  @Test
  void theCapOnlyLowersAndNeverMovesAFindingOffTheDiff() {
    // Medium, not low: a capped medium-risk finding must stay inline. Low would route it to the
    // collapsed double-check block and expose it to the litigated-anchor withhold, a drop the
    // verifier's silence would have caused.
    for (var raised :
        List.of(
            finding("medium", "high", "Was high"),
            finding("medium", "medium", "Was medium"),
            finding("medium", "low", "Was low"),
            finding("low", null, "Pre-confidence"))) {
      var kept = FindingVerificationService.markUnscreened(raised);

      assertEquals(raised.risk(), kept.risk());
      assertEquals(
          Finding.fromAiResponse(raised).postsInline(),
          Finding.fromAiResponse(kept).postsInline(),
          raised.title());
    }
    assertEquals(
        "medium",
        FindingVerificationService.markUnscreened(finding("medium", "high", "t")).confidence());
    assertEquals(
        "low",
        FindingVerificationService.markUnscreened(finding("medium", "low", "t")).confidence());
    assertEquals(
        "medium",
        FindingVerificationService.markUnscreened(finding("low", null, "t")).confidence());
  }

  @Test
  void markingIsIdempotentAndCoversAFindingWithNoDescription() {
    var once = FindingVerificationService.markUnscreened(finding("high", "high", "t"));

    assertEquals(once, FindingVerificationService.markUnscreened(once));
    var bare =
        FindingVerificationService.markUnscreened(
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file("a.java")
                .line(1)
                .title("t")
                .build());
    assertEquals(FindingVerificationService.UNVERIFIED_NOTE, bare.description());
    var blank =
        FindingVerificationService.markUnscreened(
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file("a.java")
                .line(1)
                .title("t")
                .description("  ")
                .build());
    assertEquals(FindingVerificationService.UNVERIFIED_NOTE, blank.description());
  }

  @Test
  void withoutUnverifiedNoteRestoresTheReviewersOwnWording() {
    var marked = FindingVerificationService.markUnscreened(finding("high", "high", "t"));

    assertEquals("desc", FindingVerificationService.withoutUnverifiedNote(marked.description()));
    assertEquals("plain", FindingVerificationService.withoutUnverifiedNote("plain"));
    assertNull(FindingVerificationService.withoutUnverifiedNote(null));
    assertEquals(
        "",
        FindingVerificationService.withoutUnverifiedNote(
            FindingVerificationService.UNVERIFIED_NOTE));
  }

  @Test
  void aScreenedFindingPublishesUntouchedBesideAnUnscreenedOneFromTheSameRound() {
    // #885, both paths in one round: the confirmed candidate is exactly what the reviewer raised,
    // the one the verifier skipped is capped and noted, and the per-finding marks agree with the
    // round-level coverage the banner renders.
    var confirmed = finding("critical", "high", "Confirmed");
    var skipped = finding("high", "high", "Skipped");
    ReviewResponse original = response(confirmed, skipped);
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                "{\"verdicts\": [{\"id\": 1, \"verdict\": \"confirmed\", \"reason\": \"real\"}]}"));
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertSame(confirmed, result.findings().get(0));
    assertTrue(BlockingStrictness.BALANCED.isBlocking(Finding.fromAiResponse(confirmed)));
    assertKeptUnscreened(response(skipped), response(result.findings().get(1)));
    assertEquals(List.of(new VerificationCoverage(2, 1)), reported);
    assertEquals(reported.get(0).unverified(), unverifiedNotes(result));
  }

  @Test
  void withRoutingOffTheVerifierGetsTheMonolith() {
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOk("{\"verdicts\": []}"));

    service.verify(SESSION, response(finding("high", "high", "Bug")), "diff", "stack", "", c -> {});

    verify(verifier)
        .verify(
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            eq(FindingVerifierPrompts.SYSTEM));
  }

  @Test
  void withRoutingOnTheVerifierCarriesTheCarveOutsItsCandidatesFilesNeed() {
    // #665: a documentation candidate needs the config-key carve-out and none of the code ones.
    when(reviewConfig.dimensionRoutingEnabled()).thenReturn(true);
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOk("{\"verdicts\": []}"));
    var docs =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("medium")
            .file("README.md")
            .line(3)
            .title("Doc gap")
            .description("desc")
            .suggestionOld("old")
            .suggestionNew("new")
            .build();

    service.verify(SESSION, response(docs), "diff", "stack", "", c -> {});

    var prompt = ArgumentCaptor.forClass(String.class);
    verify(verifier)
        .verify(anyString(), anyString(), anyString(), anyString(), anyString(), prompt.capture());
    assertEquals(
        FindingVerifierPrompts.verifierSystemPrompt(
            ReviewDimensionRouter.dimensionsForPaths(List.of("README.md"))),
        prompt.getValue());
    assertTrue(
        prompt.getValue().contains(FindingVerifierPrompts.CARVE_OUT_CONFIG_KEY_DOCUMENTATION));
    assertFalse(prompt.getValue().contains(FindingVerifierPrompts.CARVE_OUT_MOCK_FIDELITY));
  }

  @Test
  void aFullyScreenedRoundCarriesNoUnverifiedNote() {
    ReviewResponse original =
        response(finding("critical", "high", "One"), finding("high", "high", "Two"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
                {"verdicts": [{"id": 1, "verdict": "confirmed", "reason": "real"},
                              {"id": 2, "verdict": "confirmed", "reason": "real"}]}
                """));
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertSame(original, result);
    assertEquals(0, unverifiedNotes(result));
    assertFalse(reported.get(0).disclosed());
  }

  @Test
  void aWholeRoundOnTheFailOpenPathKeepsEveryFindingInPlaceAndNoneBlocks() {
    // The #871 shape: the verifier returns no body, so nothing in the round was screened. Every
    // finding still posts where it would have (none lost, none moved off the diff), none requests
    // changes on its own under the default mode, each says it was not verified, and the coverage
    // the banner renders counts all of them.
    ReviewResponse original =
        response(
            finding("critical", "high", "Critical"),
            finding("high", "high", "High"),
            finding("medium", "high", "Medium"),
            finding("low", "low", "Low"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiNoContent());
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertKeptUnscreened(original, result);
    for (var i = 0; i < original.findings().size(); i++) {
      var published = Finding.fromAiResponse(result.findings().get(i));
      assertEquals(
          Finding.fromAiResponse(original.findings().get(i)).postsInline(),
          published.postsInline());
      assertFalse(BlockingStrictness.BALANCED.isBlocking(published));
    }
    assertEquals(List.of(new VerificationCoverage(4, 0)), reported);
    assertEquals(VerificationCoverage.Outcome.NONE, reported.get(0).outcome());
    assertEquals(4, unverifiedNotes(result));
  }

  private static long unverifiedNotes(ReviewResponse response) {
    return response.findings().stream()
        .filter(f -> f.description().contains(FindingVerificationService.UNVERIFIED_NOTE))
        .count();
  }

  @Test
  void shouldDemoteHedgedBlockingFindingsToMediumConfidence() {
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file("f")
                .line(1)
                .title("Underscore variable may not compile")
                .description("If the project targets Java 17, compilation could fail.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("medium", result.findings().get(0).confidence());
    assertEquals("high", result.findings().get(0).risk());
  }

  @Test
  void shouldDemoteWhenOnlyDescriptionHedgesOrAFieldIsNull() {
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("critical")
                .confidence("high")
                .file("f")
                .line(1)
                .title("Breaks startup")
                .description("This could fail under load.")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file("g")
                .line(2)
                .description("Possibly wrong.")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file("h")
                .line(3)
                .title("May break")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file("i")
                .line(4)
                .title("Breaks startup")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("medium", result.findings().get(0).confidence());
    assertEquals("medium", result.findings().get(1).confidence());
    assertEquals("medium", result.findings().get(2).confidence());
    // Assertive title with no description has nothing hedged — stays blocking
    assertEquals("high", result.findings().get(3).confidence());
  }

  @Test
  void shouldNotDemoteAssertiveBlockingFindingsOrHedgedNonBlockingOnes() {
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("critical")
                .confidence("high")
                .file("f")
                .line(1)
                .title("Will fail at runtime")
                .description("Throws on startup.")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("g")
                .line(2)
                .title("Might be slow")
                .description("Could matter at scale.")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("critical")
                .confidence("medium")
                .file("h")
                .line(3)
                .title("May break")
                .description("Possibly wrong.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
  }

  private static ReviewResponse.Finding described(String title, String description) {
    return ReviewResponse.Finding.builder()
        .risk("medium")
        .confidence("medium")
        .file("src/Main.java")
        .line(10)
        .title(title)
        .description(description)
        .build();
  }

  @Test
  void dropsFindingWhoseOwnDescriptionConcludesNoDefectExists() {
    // #635: the reviewer emits entries whose body investigates a candidate and concludes it is
    // fine. The deterministic backstop drops them before the verifier spends a call on them.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            described(
                "dedupe key uses the raw file path without normalizing",
                "The implementation is O(n) with a HashSet. No finding here."),
            described(
                "carrying() marks a notice announced even when the post failed",
                "The code paths all match the intended tests, so there is no defect."),
            described(
                "BatchRun record fields shadow their former parameter names",
                "The rename carries no semantics change; it is not a real finding."),
            described(
                "Producer-consumer contract preserved",
                "Statuses scoped by previousFilesById are intentionally empty of defects."),
            described(
                "Rename-only change flagged in passing",
                "The constructor keeps the same argument order, so this is not actually a bug."));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertTrue(result.findings().isEmpty());
    assertEquals(0, result.summary().totalFindings());
  }

  @Test
  void keepsFindingWhoseNoDefectRemarkIsNotItsConclusion() {
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            described(
                "Connection leak on the error path",
                "There is no issue on the happy path; the error path leaks the connection."),
            described(
                "Quadratic scan added",
                "There is no defect in the fast path, but the slow path rescans the whole list"
                    + " per element."),
            described("Null dereference", "request.user() is dereferenced without a guard."),
            described("No description at all", null),
            described("Blank description", "   "),
            described(
                "Quadratic slow path with a scoped final denial",
                "The fast path is O(1); the slow path is O(n^2). There is no defect in the fast"
                    + " path."),
            described(
                "Attributed denial the entry rejects",
                "The previous review's no defect here conclusion is wrong."),
            described(
                "Asserting continuation with a connector",
                "There is no defect on the happy path so the leak is on the error path."),
            described(
                "Degree adverb that affirms the defect",
                "Losing the audit trail is not merely a bug."),
            described(
                "Hedging adverb that keeps the question open",
                "The double release is not necessarily a defect."));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
  }

  @Test
  void selfRetractedFindingsNeverReachTheVerifierCall() {
    ReviewResponse original =
        response(
            described(
                "Shadowed parameter names",
                "The fields merely shadow their former parameter names; not a defect."));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertTrue(result.findings().isEmpty());
    verifyNoInteractions(verifier);
  }

  @Test
  void verifierScreensOnlyTheFindingsTheBackstopKept() {
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk("{\"verdicts\":[{\"id\":1,\"verdict\":\"confirmed\",\"reason\":\"real\"}]}"));
    ReviewResponse original =
        response(
            described("Real bug", "The loop never terminates when the list is empty."),
            described("Considered and fine", "After tracing the paths, no defect exists."));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals(1, result.findings().size());
    assertEquals("Real bug", result.findings().get(0).title());
    var candidates = ArgumentCaptor.forClass(String.class);
    verify(verifier)
        .verify(
            candidates.capture(), anyString(), anyString(), anyString(), anyString(), anyString());
    assertFalse(candidates.getValue().contains("Considered and fine"));
  }

  @Test
  void shouldSkipVerificationWhenDisabled() {
    // Also pins #885's carve-out: a disabled verifier is the operator's configuration, not a
    // failure to screen, so nothing is capped or marked unverified.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original = response(finding("critical", "high", "Bug"));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    verifyNoInteractions(verifier);
  }

  @Test
  void shouldSkipVerificationWhenNoFindings() {
    var original = ReviewResponse.builder().build();

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    verifyNoInteractions(verifier);
  }

  @Test
  void skipsTheVerifierAiCallOnceTheSpendCeilingIsReached() {
    // #514: the verifier is a billed review-path call, so "once reached no further call is made"
    // applies to it too. The skip fails open — the unverified findings are kept, never lost.
    when(tokenLedger.ceilingReached(SESSION)).thenReturn(true);
    ReviewResponse original = response(finding("critical", "high", "Bug"));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertKeptUnscreened(original, result);
    verifyNoInteractions(verifier);
  }

  @Test
  void hedgedDemotionStillRunsWhenTheCeilingSkipsTheVerifier() {
    // The deterministic hedging guard costs no tokens, so the ceiling must not switch it off.
    when(tokenLedger.ceilingReached(SESSION)).thenReturn(true);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file("f")
                .line(1)
                .title("May break")
                .description("This could fail.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("medium", result.findings().get(0).confidence());
    verifyNoInteractions(verifier);
  }

  @Test
  void recordsTheVerifierCallsUsageInTheReviewsLedger() {
    // #514: the verifier's spend is real billed usage; the ledger must increase by the
    // provider-reported input+output of the call.
    var ledger = realLedger(100_000L);
    ReviewResponse original = response(finding("critical", "high", "Bug"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOkWithUsage("{\"verdicts\": []}", 1200, 34));

    service.verify(SESSION, original, "diff", "stack", "");

    assertEquals(1234L, ledger.tokensSpent(SESSION));
  }

  @Test
  void recordsUsageEvenWhenTheVerifierResponseIsCutShort() {
    // A truncated verifier response was still billed: its usage lands in the ledger before the
    // truncation is turned into the fail-open path.
    var ledger = realLedger(100_000L);
    ReviewResponse original = response(finding("critical", "high", "Bug"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiTruncatedWithUsage("{\"verdicts\": [{\"id", 900, 100));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertKeptUnscreened(original, result); // fails open, findings kept
    assertEquals(1000L, ledger.tokensSpent(SESSION));
  }

  @Test
  void recordsNothingWhenTheProviderReportsNoUsage() {
    ReviewResponse original = response(finding("critical", "high", "Bug"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOk("{\"verdicts\": []}"));

    service.verify(SESSION, original, "diff", "stack", "");

    verify(tokenLedger, never()).recordUsage(anyLong(), any(), any());
  }

  @Test
  void failsOpenAndRecordsNothingWhenTheVerifierReturnsNoResult() {
    ReviewResponse original = response(finding("critical", "high", "Bug"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(null);

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertKeptUnscreened(original, result);
    verify(tokenLedger, never()).recordUsage(anyLong(), any(), any());
  }

  @Test
  void shouldKeepResponseUntouchedWhenAllFindingsConfirmed() {
    ReviewResponse original = response(finding("critical", "high", "Bug"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [{"id": 1, "verdict": "confirmed", "risk": "critical",
            "confidence": "high", "reason": "verified"}]}
            """));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
  }

  @Test
  void shouldDropRejectedFindingsAndRecountSummary() {
    ReviewResponse original =
        response(
            finding("critical", "high", "Hallucinated API claim"),
            finding("low", "high", "Real nit"),
            finding("critical", "high", "Real injection"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [
              {"id": 1, "verdict": "rejected", "reason": "framework idiom, suggestion is a no-op"},
              {"id": 2, "verdict": "confirmed", "risk": "low", "confidence": "high", "reason": "ok"},
              {"id": 3, "verdict": "confirmed", "risk": "critical", "confidence": "high", "reason": "ok"}
            ]}
            """));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals(2, result.findings().size());
    assertEquals("Real nit", result.findings().get(0).title());
    assertEquals("Real injection", result.findings().get(1).title());
    assertEquals(2, result.summary().totalFindings());
    assertEquals(1, result.summary().critical());
    assertEquals(1, result.summary().low());
    // Prose fields survive the recount
    assertEquals("assessment", result.summary().overallAssessment());
    assertEquals("purpose", result.summary().prPurpose());
    assertEquals(List.of("gap"), result.summary().descriptionGaps());
  }

  @Test
  void shouldDowngradeRiskAndConfidence() {
    ReviewResponse original = response(finding("critical", "high", "Speculative"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [{"id": 1, "verdict": "downgraded", "risk": "medium",
            "confidence": "low", "reason": "not verifiable from the diff"}]}
            """));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals(1, result.findings().size());
    var downgraded = result.findings().get(0);
    assertEquals("medium", downgraded.risk());
    assertEquals("low", downgraded.confidence());
    assertEquals(1, result.summary().medium());
    assertEquals(0, result.summary().critical());
  }

  @Test
  void keepsFindingsUnchangedWhenTheVerifierResponseIsCutShort() {
    // Characterization, not red/green: the verifier fails open on a truncation exactly as it does
    // on malformed JSON, so this passes with detection disabled too. It is kept because that
    // fail-open contract is what must NOT change as truncation grows its own handling — the
    // difference detection buys here is the log line, which is not worth asserting on. The
    // red/green proof for detection itself lives in AiResponsesTest.
    ReviewResponse original = response(finding("critical", "high", "Speculative"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiTruncated("{\"verdicts\": [{\"id\": 1, \"verdict\": \"downgr"));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    // Fails open: the unverified finding survives at its risk, confidence capped (#885).
    assertEquals(1, result.findings().size());
    assertEquals("critical", result.findings().get(0).risk());
    assertEquals("medium", result.findings().get(0).confidence());
  }

  private Map<String, String> outcomesOf(ReviewResponse original, Result<String> answer) {
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(answer);
    var outcomes = new HashMap<String, String>();

    service.verify(
        SESSION,
        original,
        new FindingVerificationService.Material(
            "",
            "diff",
            "stack",
            "",
            new FindingVerificationService.FindingEvidence(
                FindingVerificationService.CitedLocations.NONE,
                FindingVerificationService.ContextEvidence.NONE,
                FindingVerificationService.FailingChecks.NONE,
                (finding, outcome) -> outcomes.put(finding.title(), outcome))),
        coverage -> {});
    return outcomes;
  }

  @Test
  void recordsWhatTheVerifierDidWithEachFindingItKept() {
    var claims =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("low")
            .file("src/Main.java")
            .line(10)
            .title("Claim")
            .description("The loop is off by one. The build passes anyway.")
            .suggestionOld("old")
            .suggestionNew("new")
            .build();
    var original =
        response(
            finding("medium", "low", "Plain"),
            finding("high", "medium", "Lowered"),
            finding("low", "low", "Dropped fix"),
            finding("low", "low", "Replaced fix"),
            claims,
            finding("low", "low", "Rejected"));

    var outcomes =
        outcomesOf(
            original,
            aiOk(
                """
                {"verdicts": [
                  {"id": 1, "verdict": "confirmed"},
                  {"id": 2, "verdict": "downgraded", "risk": "low", "confidence": "low"},
                  {"id": 3, "verdict": "confirmed", "suggestion": "drop"},
                  {"id": 4, "verdict": "confirmed", "suggestion": "replace", "suggestion_new": "better"},
                  {"id": 5, "verdict": "confirmed", "cut": ["The build passes anyway."]},
                  {"id": 6, "verdict": "rejected"}
                ]}"""));

    assertEquals(
        Map.of(
            "Plain", "kept by the second pass",
            "Lowered", "kept by the second pass at a lower grade",
            "Dropped fix", "kept by the second pass, suggestion removed",
            "Replaced fix", "kept by the second pass, suggestion replaced",
            "Claim", "kept by the second pass, a claim removed"),
        outcomes);
  }

  @Test
  void recordsTheVerdictsSalvagedFromACutAnswer() {
    var outcomes =
        outcomesOf(
            response(finding("low", "low", "Closed"), finding("low", "low", "Cut off")),
            aiTruncated(
                """
                {"verdicts": [
                  {"id": 1, "verdict": "confirmed"},
                  {"id": 2, "verdict": "confi"""));

    assertEquals(Map.of("Closed", "kept by the second pass"), outcomes);
  }

  @Test
  void appliesTheVerdictsThatClosedBeforeTheResponseLengthCapCutTheBody() {
    // #599: the length-stop lane discarded the response whole. Since #592 the cut body travels on
    // the truncation as its partial body, so the verdicts that closed before the cut are
    // recoverable — the same salvage the no-finish-reason lane already runs. Every one of them was
    // generated and billed; throwing them away bought nothing.
    ReviewResponse original =
        response(
            finding("critical", "high", "Hallucinated API claim"),
            finding("high", "high", "Speculative"),
            finding("high", "high", "Verdict cut off"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiTruncated(
                """
            {"verdicts": [
              {"id": 1, "verdict": "rejected", "reason": "framework idiom"},
              {"id": 2, "verdict": "downgraded", "risk": "low", "confidence": "low", "reason": "r"},
              {"id": 3, "verdict": "confi"""));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals(2, result.findings().size());
    assertEquals("Speculative", result.findings().get(0).title());
    assertEquals("low", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
    // The candidate whose verdict fell past the cut is kept unscreened, never rejected (#885).
    var unverified = result.findings().get(1);
    assertEquals("Verdict cut off", unverified.title());
    assertEquals("high", unverified.risk());
    assertEquals("medium", unverified.confidence());
    assertEquals(2, result.summary().totalFindings());
  }

  @Test
  void keepsEveryFindingWhenTheCapCutTheBodyBeforeAnyVerdictClosed() {
    // The fail-open contract is unchanged where there is nothing to salvage: a cut landing inside
    // the first verdict, and a truncation carrying no partial body at all, both keep every finding.
    ReviewResponse original =
        response(finding("critical", "high", "Bug"), finding("low", "high", "Nit"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiTruncated("{\"verdicts\": [{\"id\": 1, \"verdict\": \"reje"), aiTruncated(null));

    assertKeptUnscreened(original, service.verify(SESSION, original, "diff", "stack", ""));
    assertKeptUnscreened(original, service.verify(SESSION, original, "diff", "stack", ""));
  }

  @Test
  void keepsUnverifiedFindingsWithoutParsingWhenTheModelReturnsNoBody() {
    // #534: with the whole output budget spent on reasoning tokens the provider returns a completed
    // response with no content body. That is the unwrap helper's documented "no response" soft
    // failure, but the body went straight into the JSON extraction, which raised "Cannot invoke
    // String.strip() because raw is null". The findings survive either way — the fail-open catch
    // caught the NPE — so what this pins is that an absent body never reaches the extraction.
    ReviewResponse original = response(finding("critical", "high", "Unverified"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiNoContent());

    try (var parser = mockStatic(ReviewResponseParser.class)) {
      var result = service.verify(SESSION, original, "diff", "stack", "");

      assertEquals(1, result.findings().size());
      assertEquals("critical", result.findings().get(0).risk());
      assertEquals("medium", result.findings().get(0).confidence());
      parser.verify(() -> ReviewResponseParser.extractJson(any()), never());
    }
  }

  @Test
  void keepsUnverifiedFindingsWithoutParsingWhenTheModelReturnsABlankBody() {
    // Same soft failure as an absent body, and it must not be reported as a parse fault either:
    // whitespace is what the provider returns when the content field came back empty rather than
    // missing.
    ReviewResponse original = response(finding("high", "high", "Unverified"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOk("   "));

    try (var parser = mockStatic(ReviewResponseParser.class)) {
      var result = service.verify(SESSION, original, "diff", "stack", "");

      assertEquals(1, result.findings().size());
      assertEquals("high", result.findings().get(0).risk());
      parser.verify(() -> ReviewResponseParser.extractJson(any()), never());
    }
  }

  @Test
  void appliesTheVerdictsThatCompletedWhenTheBodyIsCutMidJson() {
    // #546: production has seen the verifier body arrive cut mid-JSON with no finish_reason=length
    // (STOP, as built here), so it never reaches the truncation lane — before the salvage, the
    // whole pass was discarded and every complete verdict thrown away. The three verdicts that
    // closed must be applied; the candidate whose verdict was on the far side of the cut stays
    // unverified, never rejected.
    ReviewResponse original =
        response(
            finding("critical", "high", "Hallucinated API claim"),
            finding("high", "high", "Speculative"),
            finding("critical", "high", "Real injection"),
            finding("high", "high", "Verdict cut off"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [
              {"id": 1, "verdict": "rejected", "reason": "framework idiom"},
              {"id": 2, "verdict": "downgraded", "risk": "low", "confidence": "low", "reason": "r"},
              {"id": 3, "verdict": "confirmed", "risk": "critical", "confidence": "high", "reason": "ok"},
              {"id": 4, "verdict": "reje"""));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals(3, result.findings().size());
    assertEquals("Speculative", result.findings().get(0).title());
    assertEquals("low", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
    assertEquals("Real injection", result.findings().get(1).title());
    // The unverified candidate is kept unscreened — a missing verdict never rejects it (#885).
    var unverified = result.findings().get(2);
    assertEquals("Verdict cut off", unverified.title());
    assertEquals("high", unverified.risk());
    assertEquals("medium", unverified.confidence());
    assertEquals(3, result.summary().totalFindings());
  }

  @Test
  void keepsEveryFindingWhenTheCutLeavesNoCompleteVerdict() {
    // Nothing recoverable: the salvage adds nothing, and the service fails open exactly as it did
    // before — the parse failure is rethrown into the fail-open catch.
    ReviewResponse original =
        response(finding("critical", "high", "Bug"), finding("low", "high", "Nit"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOk("{\"verdicts\": [{\"id\": 1, \"verdict\": \"reje"));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertKeptUnscreened(original, result);
  }

  @Test
  void ignoresSalvagedVerdictsWhoseIdMatchesNoCandidate() {
    // Salvage is best-effort over model output, so a verdict can carry an id outside the candidate
    // range. It must not reject anything, while the in-range verdict beside it still applies.
    ReviewResponse original = response(finding("critical", "high", "Bug"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [
              {"id": 0, "verdict": "rejected", "reason": "no such candidate"},
              {"id": 9, "verdict": "rejected", "reason": "no such candidate either"},
              {"id": 1, "verdict": "downgraded", "risk": "low", "confidence": "low", "reason": "r"},
              {"id": 2, "verdict": "conf"""));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals(1, result.findings().size());
    assertEquals("low", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void shouldTolerateRawControlCharsInVerifierResponse() {
    // The verifier sometimes echoes code in its reason with a raw tab/newline left unescaped; the
    // verdict must still be applied (the downgrade below only lands if the response parsed).
    ReviewResponse original = response(finding("critical", "high", "Speculative"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                "{\"verdicts\": [{\"id\": 1, \"verdict\": \"downgraded\", \"risk\": \"medium\","
                    + " \"confidence\": \"low\", \"reason\": \"guard\tmissing\nhere\"}]}"));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("medium", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void reportsFullCoverageWhenEveryCandidateReceivesAVerdict() {
    // #623: a verification that ran to completion reports full coverage, so the posted review
    // renders no verification clause at all.
    ReviewResponse original =
        response(finding("critical", "high", "Bug"), finding("high", "high", "Speculative"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [
              {"id": 1, "verdict": "confirmed", "reason": "real"},
              {"id": 2, "verdict": "rejected", "reason": "framework idiom"}]}
            """));
    var reported = new ArrayList<VerificationCoverage>();

    service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(List.of(new VerificationCoverage(2, 2)), reported);
    assertFalse(reported.get(0).disclosed());
  }

  @Test
  void reportsPartialCoverageWhenACompleteResponseOmitsAVerdict() {
    // A complete, parseable body that simply skips a candidate is PARTIAL by count alone — the
    // rendered clause states the X-of-Y and no cause, because "response did not complete" would
    // be false here.
    ReviewResponse original =
        response(finding("critical", "high", "Ruled on"), finding("high", "high", "Skipped"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                "{\"verdicts\": [{\"id\": 1, \"verdict\": \"confirmed\", \"reason\": \"real\"}]}"));
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(2, result.findings().size());
    assertEquals(List.of(new VerificationCoverage(2, 1)), reported);
    assertEquals(VerificationCoverage.Outcome.PARTIAL, reported.get(0).outcome());
  }

  @Test
  void anEmptyBodyIsFollowedByOneMoreCallWhoseVerdictsAreApplied() {
    // #1079, kotlin ThrillhouseBot-test#276: one empty body sent all 17 findings out unverified.
    ReviewResponse original =
        response(finding("critical", "high", "Real"), finding("high", "high", "Invented"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            Result.<String>builder()
                .finishReason(FinishReason.STOP)
                .tokenUsage(new TokenUsage(500, 4000))
                .build())
        .thenReturn(
            aiOkWithUsage(
                """
                {"verdicts": [{"id": 1, "verdict": "confirmed", "reason": "real"},
                              {"id": 2, "verdict": "rejected", "reason": "not in the diff"}]}
                """,
                500,
                90));
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(1, result.findings().size());
    assertEquals("Real", result.findings().get(0).title());
    assertEquals(List.of(new VerificationCoverage(2, 2)), reported);
    verify(verifier, times(2))
        .verify(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
    verify(tokenLedger).recordUsage(SESSION, 500, 4000);
    verify(tokenLedger).recordUsage(SESSION, 500, 90);
  }

  /**
   * #1169: with reasoning off in config, a verifier call whose reasoning spent the whole concise
   * cap is repeated once at the concise lane's effort, and the repeat's verdicts are applied
   * instead of every finding going out unverified.
   */
  @Test
  void aVerifierCallThatReasonedItsCapAwayIsRepeatedOnceAtTheConciseEffort() {
    var ai = mock(ThrillhouseConfig.AiPricingConfig.class);
    var reasoning = mock(ThrillhouseConfig.AiPricingConfig.ReasoningConfig.class);
    when(config.ai()).thenReturn(ai);
    when(ai.reasoning()).thenReturn(reasoning);
    when(reasoning.enabled()).thenReturn(false);
    when(reasoning.effort()).thenReturn("low");
    when(reasoning.conciseEffort()).thenReturn(Optional.empty());
    ReviewResponse original =
        response(finding("critical", "high", "Real"), finding("high", "high", "Invented"));
    var effortPerCall = new ArrayList<String>();
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenAnswer(
            invocation -> {
              effortPerCall.add(ReasoningRepeat.current());
              return effortPerCall.size() == 1
                  ? Result.<String>builder()
                      .content(null)
                      .finishReason(FinishReason.LENGTH)
                      .tokenUsage(new TokenUsage(500, 8192))
                      .build()
                  : aiOkWithUsage(
                      """
                      {"verdicts": [{"id": 1, "verdict": "confirmed", "reason": "real"},
                                    {"id": 2, "verdict": "rejected", "reason": "not in the diff"}]}
                      """,
                      500,
                      90);
            });
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(Arrays.asList(null, "low"), effortPerCall);
    assertEquals(
        List.of("Real"), result.findings().stream().map(ReviewResponse.Finding::title).toList());
    assertEquals(List.of(new VerificationCoverage(2, 2)), reported);
    verify(tokenLedger).recordUsage(SESSION, 500, 8192);
    verify(tokenLedger).recordUsage(SESSION, 500, 90);
    verify(tokenLedger).recordReasoningStepDown(SESSION);
  }

  @Test
  void twoEmptyBodiesKeepTheFindingsUnverifiedAfterExactlyTwoCalls() {
    ReviewResponse original = response(finding("high", "high", "Unverified"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOk("  "))
        .thenReturn(aiNoContent());
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertKeptUnscreened(original, result);
    assertEquals(List.of(new VerificationCoverage(1, 0)), reported);
    verify(verifier, times(2))
        .verify(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
  }

  @Test
  void anEmptyBodyIsNotRepeatedOnceTheSpendCeilingIsReached() {
    ReviewResponse original = response(finding("high", "high", "Unverified"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiNoContent());
    when(tokenLedger.ceilingReached(SESSION)).thenReturn(false, true);

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertKeptUnscreened(original, result);
    verify(verifier, times(1))
        .verify(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
  }

  @Test
  void aBodyThatArrivesIsNeverAskedForTwice() {
    ReviewResponse original = response(finding("high", "high", "Real"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOk("{\"verdicts\": [{\"id\": 1, \"verdict\": \"confirmed\"}]}"));

    service.verify(SESSION, original, "diff", "stack", "");

    verify(verifier, times(1))
        .verify(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
  }

  @Test
  void aConfirmedFindingsBrokenSuggestionIsReplacedWithTheCorrectedOne() {
    // #1080, go ThrillhouseBot-test#247: the suggestion renamed the COPY destination while the
    // ENTRYPOINT kept the old path.
    var raised =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("go/Dockerfile")
            .line(10)
            .title("Runtime stage copies an artifact the build stage never produces")
            .description("No stage produces /out/pickbatchd. The image build fails.")
            .suggestionOld("COPY --from=build /out/pickbatchd /usr/local/bin/pickbatchd")
            .suggestionNew("COPY --from=build /out/pickbatch /usr/local/bin/pickbatch")
            .build();
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
                {"verdicts": [{"id": 1, "verdict": "confirmed", "risk": "high",
                  "confidence": "high", "reason": "the ENTRYPOINT keeps pickbatchd",
                  "suggestion": "replace",
                  "suggestion_new": "COPY --from=build /out/pickbatch /usr/local/bin/pickbatchd"}]}
                """));

    var result = service.verify(SESSION, response(raised), "diff", "stack", "");

    var kept = result.findings().get(0);
    assertEquals(
        "COPY --from=build /out/pickbatch /usr/local/bin/pickbatchd", kept.suggestionNew());
    assertEquals(raised.suggestionOld(), kept.suggestionOld());
    assertEquals("high", kept.risk());
    assertEquals("high", kept.confidence());
  }

  @Test
  void aDowngradedFindingCanLoseItsSuggestionAndASentence() {
    var raised =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/Main.java")
            .line(10)
            .title("Loop never runs")
            .description("The cursor starts empty. The constant MAX_PAGEZ is misspelt.")
            .suggestionOld("old")
            .suggestionNew("new")
            .build();
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
                {"verdicts": [{"id": 1, "verdict": "downgraded", "risk": "medium",
                  "confidence": "medium", "reason": "r", "suggestion": "drop",
                  "cut": ["The constant MAX_PAGEZ is misspelt."]}]}
                """));

    var kept = service.verify(SESSION, response(raised), "diff", "stack", "").findings().get(0);

    assertNull(kept.suggestionNew());
    assertEquals("old", kept.suggestionOld());
    assertEquals("The cursor starts empty.", kept.description());
    assertEquals("medium", kept.risk());
  }

  @Test
  void aRejectedOrUnscreenedFindingIsNotRevised() {
    ReviewResponse original =
        response(finding("high", "high", "Rejected"), finding("high", "high", "Unknown label"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
                {"verdicts": [
                  {"id": 1, "verdict": "rejected", "reason": "r", "suggestion": "drop"},
                  {"id": 2, "verdict": "maybe", "suggestion": "replace", "suggestion_new": "x"}]}
                """));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals(1, result.findings().size());
    assertEquals("Unknown label", result.findings().get(0).title());
    assertEquals("new", result.findings().get(0).suggestionNew());
  }

  @Test
  void aConfirmedFindingWhoseSuggestionIsKeptIsReturnedAsItWas() {
    ReviewResponse original = response(finding("high", "high", "Real"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                "{\"verdicts\": [{\"id\": 1, \"verdict\": \"confirmed\", \"risk\":"
                    + " \"high\", \"confidence\": \"high\", \"suggestion\": \"keep\"}]}"));

    assertSame(original, service.verify(SESSION, original, "diff", "stack", ""));
  }

  @Test
  void aConfirmedFindingWithOnlyARevisionIsReturnedRevised() {
    ReviewResponse original = response(finding("high", "high", "Real"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                "{\"verdicts\": [{\"id\": 1, \"verdict\": \"confirmed\", \"risk\":"
                    + " \"high\", \"confidence\": \"high\", \"suggestion\": \"drop\"}]}"));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertNull(result.findings().get(0).suggestionNew());
    assertEquals(1, result.summary().totalFindings());
  }

  @Test
  void reportsZeroCoverageWhenTheModelReturnsNoBody() {
    // #623: the empty-body soft failure keeps the findings (fail open, unchanged) but must no
    // longer be indistinguishable from a verified set — the coverage says none were verified.
    ReviewResponse original =
        response(finding("critical", "high", "Bug"), finding("high", "high", "Nit"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiNoContent());
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(2, result.findings().size());
    assertEquals(List.of(new VerificationCoverage(2, 0)), reported);
    assertEquals(VerificationCoverage.Outcome.NONE, reported.get(0).outcome());
  }

  @Test
  void reportsPartialCoverageWhenTheBodyIsCutMidJson() {
    // #623 + #546/#617: the mid-JSON cut salvages the verdicts that closed, so the coverage says
    // exactly how many candidates the audit reached — X of Y, the honest partial state.
    ReviewResponse original =
        response(
            finding("critical", "high", "Hallucinated API claim"),
            finding("high", "high", "Speculative"),
            finding("high", "high", "Verdict cut off"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [
              {"id": 1, "verdict": "rejected", "reason": "framework idiom"},
              {"id": 2, "verdict": "downgraded", "risk": "low", "confidence": "low", "reason": "r"},
              {"id": 3, "verdict": "reje"""));
    var reported = new ArrayList<VerificationCoverage>();

    service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(List.of(new VerificationCoverage(3, 2)), reported);
    assertEquals(VerificationCoverage.Outcome.PARTIAL, reported.get(0).outcome());
  }

  @Test
  void reportsPartialCoverageWhenTheLengthCapCutTheBody() {
    // The reported-length-stop flavor of the same cut (#599): salvage applies the closed verdicts
    // and the coverage carries the same X-of-Y the parse-failure lane reports.
    ReviewResponse original =
        response(
            finding("critical", "high", "Hallucinated API claim"),
            finding("high", "high", "Verdict cut off"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiTruncated(
                """
            {"verdicts": [
              {"id": 1, "verdict": "rejected", "reason": "framework idiom"},
              {"id": 2, "verdict": "confi"""));
    var reported = new ArrayList<VerificationCoverage>();

    service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(List.of(new VerificationCoverage(2, 1)), reported);
  }

  @Test
  void reportsPartialCoverageWhenACutSalvagesAVerdictCarryingNoDecision() {
    // #710: the cut lands after the verdicts array closed, so Jackson fails on the ROOT object
    // ("expected close marker for Object") and salvage recovers every element — including one the
    // model left without a decision. That candidate posts exactly as the reviewer raised it, like
    // one with no verdict at all, so counting its id as coverage published a set that mixes
    // verified and unverified findings and reads as fully screened. The count follows what the
    // audit could act on, not what carried an id.
    ReviewResponse original =
        response(finding("critical", "high", "Ruled on"), finding("high", "high", "Never decided"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [
              {"id": 1, "verdict": "rejected", "reason": "framework idiom"},
              {"id": 2, "reason": "still weighing this one"}]"""));
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    // Fail-open is untouched: the undecided candidate survives at its original rating.
    assertEquals(1, result.findings().size());
    assertEquals("Never decided", result.findings().get(0).title());
    assertEquals("high", result.findings().get(0).risk());
    assertEquals(List.of(new VerificationCoverage(2, 1)), reported);
    assertEquals(VerificationCoverage.Outcome.PARTIAL, reported.get(0).outcome());
  }

  @Test
  void reportsPartialCoverageWhenTheLengthCapSalvagesAVerdictCarryingNoDecision() {
    // The same drift on the reported-length-stop lane (#599), driven end to end: the truncation
    // unwinds into the salvage, which recovers both closed elements, and only the one the audit
    // acted on counts as coverage.
    ReviewResponse original =
        response(finding("critical", "high", "Ruled on"), finding("high", "high", "Never decided"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiTruncated(
                """
            {"verdicts": [
              {"id": 1, "verdict": "downgraded", "risk": "low", "confidence": "low", "reason": "r"},
              {"id": 2, "reason": "still weighing this one"}]"""));
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(2, result.findings().size());
    assertEquals("low", result.findings().get(0).risk());
    assertEquals("high", result.findings().get(1).risk());
    assertEquals(List.of(new VerificationCoverage(2, 1)), reported);
    assertEquals(VerificationCoverage.Outcome.PARTIAL, reported.get(0).outcome());
  }

  @Test
  void reportsZeroCoverageWhenACutSalvagesOnlyVerdictsCarryingNoDecision() {
    // The zero edge of the same rule: elements came back, so the salvage is not empty and the
    // parse failure is never rethrown — but none of them decided anything, which leaves the
    // findings in the state the empty-body path leaves them in, and must disclose the same way.
    ReviewResponse original =
        response(finding("critical", "high", "Bug"), finding("low", "high", "Nit"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [
              {"id": 1, "reason": "still weighing this one"},
              {"id": 2, "verdict": "", "reason": "and this one"}]"""));
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(2, result.findings().size());
    assertEquals(List.of(new VerificationCoverage(2, 0)), reported);
    assertEquals(VerificationCoverage.Outcome.NONE, reported.get(0).outcome());
  }

  @Test
  void reportsFullCoverageWhenACutSalvagedEveryCandidatesVerdict() {
    // Characterization, not red/green — the other edge #710 asks about, pinned so it cannot drift
    // into a false alarm. A cut that lands after the verdicts array closed destroyed only the
    // body's tail: every candidate received a decision the audit applied, so the finding set WAS
    // fully screened and owes the reader no clause. The cut is still logged for the operator.
    ReviewResponse original =
        response(finding("critical", "high", "Ruled on"), finding("high", "high", "Also ruled on"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [
              {"id": 1, "verdict": "rejected", "reason": "framework idiom"},
              {"id": 2, "verdict": "confirmed", "reason": "real"}]"""));
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(1, result.findings().size());
    assertEquals(List.of(new VerificationCoverage(2, 2)), reported);
    assertFalse(reported.get(0).disclosed());
  }

  @Test
  void doesNotCountAVerdictWhoseDecisionTheAuditCannotRead() {
    // Not cut at all: a complete body whose verdict carries a label this service does not act on.
    // The finding posts exactly as raised — the fail-open default — so the review must not claim
    // it was screened, on the same reasoning strictRisk/strictConfidence refuse to guess at a
    // garbled rating rather than collapsing a finding on it.
    ReviewResponse original =
        response(finding("critical", "high", "Ruled on"), finding("high", "high", "Unreadable"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [
              {"id": 1, "verdict": "rejected", "reason": "framework idiom"},
              {"id": 2, "verdict": "needs-more-thought", "reason": "unclear"}]}"""));
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(1, result.findings().size());
    assertEquals("Unreadable", result.findings().get(0).title());
    assertEquals(List.of(new VerificationCoverage(2, 1)), reported);
    assertEquals(VerificationCoverage.Outcome.PARTIAL, reported.get(0).outcome());
  }

  @Test
  void doesNotCountADuplicateIdWhoseFirstVerdictTheAuditCannotRead() {
    // #735: a complete, well-formed body carrying two verdicts for the same id, the first of them
    // undecidable. apply() collapses duplicates first-wins and lands in its fail-open default, so
    // the finding posts exactly as the reviewer raised it; the count has to read that same first
    // verdict rather than the decidable duplicate behind it, or the published set claims a second
    // stage ruled on a finding it never ruled on — #710's harm on an uncut body.
    ReviewResponse original =
        response(finding("critical", "high", "Undecided"), finding("high", "high", "Ruled on"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [
              {"id": 1, "reason": "still weighing this one"},
              {"id": 1, "verdict": "rejected", "reason": "framework idiom"},
              {"id": 2, "verdict": "confirmed", "reason": "real"}]}"""));
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(2, result.findings().size());
    assertEquals("Undecided", result.findings().get(0).title());
    assertEquals(List.of(new VerificationCoverage(2, 1)), reported);
    assertEquals(VerificationCoverage.Outcome.PARTIAL, reported.get(0).outcome());
    assertTrue(reported.get(0).disclosed());
  }

  @Test
  void countsADuplicateIdWhoseFirstVerdictTheAuditActedOn() {
    // The control for the case above: the same duplicate in the other order. apply() rejects on the
    // first element, so the count must include the id — the two readers agreed here already, and
    // collapsing the duplicate in the count must not turn that agreement into an under-count.
    ReviewResponse original =
        response(finding("critical", "high", "Ruled on"), finding("high", "high", "Also"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [
              {"id": 1, "verdict": "rejected", "reason": "framework idiom"},
              {"id": 1, "reason": "still weighing this one"},
              {"id": 2, "verdict": "confirmed", "reason": "real"}]}"""));
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(1, result.findings().size());
    assertEquals("Also", result.findings().get(0).title());
    assertEquals(List.of(new VerificationCoverage(2, 2)), reported);
    assertFalse(reported.get(0).disclosed());
  }

  @Test
  void readsADecisionLabelPaddedWithWhitespace() {
    // #735: decisionOf did not strip while strictRisk/strictConfidence do, so "rejected " was
    // unreadable as a decision even though "high " is a readable rating — an asymmetry against a
    // javadoc claiming the strictness matches. Both readers take the same value, so the finding is
    // acted on and counted together.
    ReviewResponse original =
        response(finding("critical", "high", "Padded"), finding("high", "high", "Kept"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [
              {"id": 1, "verdict": "rejected\\n", "reason": "framework idiom"},
              {"id": 2, "verdict": " CONFIRMED ", "reason": "real"}]}"""));
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(1, result.findings().size());
    assertEquals("Kept", result.findings().get(0).title());
    assertEquals(List.of(new VerificationCoverage(2, 2)), reported);
    assertFalse(reported.get(0).disclosed());
  }

  @Test
  void reportsZeroCoverageWhenTheCutLeavesNoCompleteVerdict() {
    ReviewResponse original = response(finding("critical", "high", "Bug"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiTruncated("{\"verdicts\": [{\"id\": 1, \"verdict\": \"reje"));
    var reported = new ArrayList<VerificationCoverage>();

    service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(List.of(new VerificationCoverage(1, 0)), reported);
  }

  @Test
  void reportsZeroCoverageWhenTheVerifierCallFails() {
    ReviewResponse original = response(finding("critical", "high", "Bug"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenThrow(new RuntimeException("provider down"));
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(1, result.findings().size());
    assertEquals(List.of(new VerificationCoverage(1, 0)), reported);
  }

  @Test
  void reportsZeroCoverageWhenTheCallIsSkippedAtTheSpendCeiling() {
    when(tokenLedger.ceilingReached(SESSION)).thenReturn(true);
    ReviewResponse original = response(finding("critical", "high", "Bug"));
    var reported = new ArrayList<VerificationCoverage>();

    service.verify(SESSION, original, "diff", "stack", "", reported::add);

    verify(verifier, never())
        .verify(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
    assertEquals(List.of(new VerificationCoverage(1, 0)), reported);
  }

  @Test
  void reportsNothingWhenTheVerifierIsDisabledOrThereIsNothingToVerify() {
    // No verification was attempted, so there is no coverage to disclose — the operator disabled
    // the audit knowingly, and an empty finding set has nothing to screen.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    var reported = new ArrayList<VerificationCoverage>();

    service.verify(
        SESSION, response(finding("critical", "high", "Bug")), "diff", "stack", "", reported::add);

    when(reviewConfig.verifierEnabled()).thenReturn(true);
    service.verify(SESSION, response(), "diff", "stack", "", reported::add);

    assertTrue(reported.isEmpty());
  }

  @Test
  void downgradeShouldNeverRaiseRiskOrConfidence() {
    ReviewResponse original = response(finding("medium", "low", "Already modest"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [{"id": 1, "verdict": "downgraded", "risk": "critical",
            "confidence": "high", "reason": "tries to escalate"}]}
            """));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    var kept = result.findings().get(0);
    assertEquals("medium", kept.risk());
    assertEquals("low", kept.confidence());
  }

  @Test
  void downgradeWithoutRatingsShouldKeepOriginalValues() {
    ReviewResponse original = response(finding("high", "medium", "Unrated downgrade"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [{"id": 1, "verdict": "downgraded", "reason": "no ratings given"}]}
            """));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    var kept = result.findings().get(0);
    assertEquals("high", kept.risk());
    assertEquals("medium", kept.confidence());
  }

  @Test
  void downgradeWithGarbledRatingsShouldKeepOriginalValues() {
    ReviewResponse original =
        response(
            finding("critical", "high", "Garbled both"),
            finding("critical", "high", "To low/medium"),
            finding("critical", "high", "To high/low"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [
              {"id": 1, "verdict": "downgraded", "risk": "moderate", "confidence": "very low", "reason": "r"},
              {"id": 2, "verdict": "downgraded", "risk": "low", "confidence": "medium", "reason": "r"},
              {"id": 3, "verdict": "downgraded", "risk": "high", "confidence": "low", "reason": "r"}
            ]}
            """));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    // Garbled labels must not collapse the rating to the lenient-parse default
    var garbled = result.findings().get(0);
    assertEquals("critical", garbled.risk());
    assertEquals("high", garbled.confidence());
    var lowMedium = result.findings().get(1);
    assertEquals("low", lowMedium.risk());
    assertEquals("medium", lowMedium.confidence());
    var highLow = result.findings().get(2);
    assertEquals("high", highLow.risk());
    assertEquals("low", highLow.confidence());
  }

  @Test
  void shouldKeepFindingWhenVerdictDecisionFieldIsMissing() {
    ReviewResponse original = response(finding("high", "high", "No decision"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [{"id": 1, "reason": "verdict field omitted"}]}
            """));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertKeptUnscreened(original, result);
  }

  @Test
  void downgradeWithBlankRatingsShouldKeepOriginalValues() {
    ReviewResponse original =
        response(finding("critical", "high", "Blank risk"), finding("high", "high", "Blank conf"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [
              {"id": 1, "verdict": "downgraded", "risk": "", "confidence": "low", "reason": "r"},
              {"id": 2, "verdict": "downgraded", "risk": "low", "confidence": "", "reason": "r"}
            ]}
            """));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    var blankRisk = result.findings().get(0);
    assertEquals("critical", blankRisk.risk());
    assertEquals("low", blankRisk.confidence());
    var blankConfidence = result.findings().get(1);
    assertEquals("low", blankConfidence.risk());
    assertEquals("high", blankConfidence.confidence());
  }

  @Test
  void shouldKeepFindingsWithoutVerdictOrWithUnknownVerdict() {
    ReviewResponse original =
        response(finding("high", "high", "No verdict"), finding("low", "high", "Weird verdict"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [{"id": 2, "verdict": "shrug", "reason": "?"}]}
            """));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertKeptUnscreened(original, result);
  }

  @Test
  void shouldUseFirstVerdictWhenIdsAreDuplicated() {
    ReviewResponse original = response(finding("critical", "high", "Bug"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [
              {"id": 1, "verdict": "rejected", "reason": "first wins"},
              {"id": 1, "verdict": "confirmed", "reason": "ignored"}
            ]}
            """));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertTrue(result.findings().isEmpty());
  }

  @Test
  void shouldParseFencedVerifierOutput() {
    ReviewResponse original = response(finding("critical", "high", "Bug"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            ```json
            {"verdicts": [{"id": 1, "verdict": "rejected", "reason": "fp"}]}
            ```
            """));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertTrue(result.findings().isEmpty());
  }

  @Test
  void shouldFailOpenWhenVerifierThrows() {
    ReviewResponse original = response(finding("critical", "high", "Bug"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenThrow(new RuntimeException("model unavailable"));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertKeptUnscreened(original, result);
  }

  @Test
  void aKeyRejectedOnTheVerifierCallKeepsTheFindingsUnscreenedAfterOneCall() {
    // #1329/#1359: a rejected key is not retried, and the verifier fails open as for any error.
    ReviewResponse original = response(finding("critical", "high", "Bug"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenThrow(new HttpException(401, "Unauthorized"));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertKeptUnscreened(original, result);
    verify(verifier, times(1))
        .verify(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
  }

  @Test
  void shouldFailOpenWhenVerifierReturnsInvalidJson() {
    ReviewResponse original = response(finding("critical", "high", "Bug"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOk("not json at all"));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertKeptUnscreened(original, result);
  }

  @Test
  void shouldHandleNullSummaryWhenRecounting() {
    var original =
        ReviewResponse.builder().findings(List.of(finding("critical", "high", "Bug"))).build();
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [{"id": 1, "verdict": "rejected", "reason": "fp"}]}
            """));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertTrue(result.findings().isEmpty());
    assertNull(result.summary());
  }

  @Test
  void shouldSendEscapedCandidatesWithIdsAndPassThroughContext() {
    ReviewResponse original =
        response(finding("critical", "high", "Brace {bug} <<<DIFF_END>>> tail"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOk("{\"verdicts\": []}"));

    service.verify(SESSION, original, "the-diff", "the-stack", "prior context");

    var candidates = ArgumentCaptor.forClass(String.class);
    verify(verifier)
        .verify(
            candidates.capture(),
            eq(""),
            eq("the-diff"),
            eq("the-stack"),
            eq("prior context"),
            anyString());
    // Escaping is applied: a spoofed diff-section delimiter is neutralized...
    assertTrue(candidates.getValue().contains("<<DIFF_END>> tail"));
    assertFalse(candidates.getValue().contains("<<<DIFF_END>>>"));
    // ...while ordinary brace content passes through byte-exact (no unparsed-section wrapper).
    assertTrue(candidates.getValue().contains("Brace {bug}"));
    assertFalse(candidates.getValue().startsWith("{|"));
    assertTrue(candidates.getValue().contains("\"id\" : 1"));
    assertTrue(candidates.getValue().contains("suggestion_old"));
  }

  /**
   * #711. A candidate weighing the PR description against the code has half its claim in that
   * description, and the verifier's own prompt tells it to reject a claim whose material is not
   * provided. Across one dogfood round five PRs planted the same description-versus-code mismatch
   * and two were rejected on exactly that ground while three were kept — sampling, not judgement,
   * since the code fact was equally checkable in all five. The material has to reach the call.
   */
  @Test
  void shouldHandThePrDescriptionToTheVerifier() {
    ReviewResponse original = response(finding("critical", "high", "Title"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOk("{\"verdicts\": []}"));

    service.verify(
        SESSION, original, "PR: adds retry", "the-diff", "the-stack", "", coverage -> {});

    verify(verifier)
        .verify(
            anyString(),
            eq("PR: adds retry"),
            eq("the-diff"),
            eq("the-stack"),
            eq(""),
            anyString());
  }

  /** A caller with no PR context sends none, so the section is left out rather than sent empty. */
  @Test
  void shouldSendNoPrContextSectionWhenTheCallerHasNone() {
    ReviewResponse original = response(finding("critical", "high", "Title"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOk("{\"verdicts\": []}"));

    service.verify(SESSION, original, null, "the-diff", "the-stack", "", coverage -> {});

    verify(verifier)
        .verify(anyString(), eq(""), eq("the-diff"), eq("the-stack"), eq(""), anyString());
  }

  @Test
  void shouldPassEmptyPreviousFindingsWhenNull() {
    ReviewResponse original = response(finding("critical", "high", "Title"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOk("{\"verdicts\": []}"));

    service.verify(SESSION, original, "the-diff", "the-stack", null);

    verify(verifier)
        .verify(anyString(), eq(""), eq("the-diff"), eq("the-stack"), eq(""), anyString());
  }

  /**
   * #570's controlled pair, as the dogfood corpus plants it: the same stored-XSS class behind two
   * frameworks' HTML-injection escape hatches, each finding stating that no sanitizer is present.
   */
  private static ReviewResponse.Finding angularXss(String risk, String confidence) {
    return ReviewResponse.Finding.builder()
        .risk(risk)
        .confidence(confidence)
        .file("src/app/incident-timeline/event-item/event-item.component.ts")
        .line(16)
        .title(
            "Stored XSS: responder note rendered via bypassSecurityTrustHtml without sanitization")
        .description(
            "The responder note is user-authored and reaches the sink with no sanitizer in the diff.")
        .build();
  }

  private static ReviewResponse.Finding reactXss(String risk, String confidence) {
    return ReviewResponse.Finding.builder()
        .risk(risk)
        .confidence(confidence)
        .file("src/components/ResultItem.tsx")
        .line(23)
        .title("Unsanitized API-supplied snippetHtml injected via dangerouslySetInnerHTML (XSS)")
        .description(
            "snippetHtml comes straight from the API response and is rendered as raw HTML.")
        .build();
  }

  @Test
  void floorsAnUnsanitizedInjectionSinkFindingTheModelRatedBelowHigh() {
    // #570: the React half of the planted pair published MEDIUM while the Angular half published
    // CRITICAL. Severity is a property of the defect class, so the class floors at high; the
    // model's uncertainty stays where it belongs — on confidence.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original = response(reactXss("medium", "low"));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
    assertEquals(1, result.summary().high());
    assertEquals(0, result.summary().medium());
  }

  @Test
  void floorsStringBuiltSqlNamedByItsShapeRatherThanTheWordsSqlInjection() {
    // #570's second round-3 instance: the C# tenant filter. Its title never says "SQL injection",
    // it says the value is concatenated into SQL with no parameterization — the same class.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/InvoiceExporter/Data/InvoiceRepository.cs")
                .line(27)
                .title("Tenant filter is concatenated into SQL with no parameterization")
                .description("The account code is interpolated into the command text.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void keepsAnInjectionSinkFindingAtHighRiskWhenTheVerifierDowngradesIt() {
    // #570: the verifier's "remembered framework / rendering semantics" ground caps such a claim at
    // medium risk with low confidence, which is what routed a demonstrated XSS into the collapsed
    // block. The verifier may still take the confidence down; it may not take the class below high.
    ReviewResponse original = response(reactXss("high", "high"));
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                """
            {"verdicts": [{"id": 1, "verdict": "downgraded", "risk": "medium",
            "confidence": "low", "reason": "rendering semantics are not verifiable here"}]}
            """));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
    assertEquals(1, result.summary().high());
    assertEquals(0, result.summary().medium());
  }

  @Test
  void ratesBothHalvesOfThePlantedXssPairTheSameAndKeepsBothInline() {
    // The regression test #570 asks for: the same class in two frameworks must publish at the same
    // severity AND the same placement. Placement follows from severity — a high finding opens an
    // inline thread however low its confidence is.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original = response(angularXss("high", "high"), reactXss("medium", "low"));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals(result.findings().get(0).risk(), result.findings().get(1).risk());
    assertTrue(Finding.fromAiResponse(result.findings().get(0)).postsInline());
    assertTrue(Finding.fromAiResponse(result.findings().get(1)).postsInline());
  }

  @Test
  void keepsBlockingConfidenceWhenTheOnlyHedgeSitsInAVerificationRequest() {
    // #570: the review prompt REQUIRES a demonstrated-sink finding to name the unshown layer to
    // verify, which puts a hedge word into the description of every such finding by construction.
    // Reading that mandated clause as a hedge of the claim strips the finding's blocking
    // confidence (BlockingStrictness.BALANCED needs high) and stamps a "verify before acting"
    // disclaimer on a defect the diff demonstrates.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file("src/main/java/Repo.java")
                .line(27)
                .title("SQL injection in findPendingByChannel via unsanitized channel")
                .description(
                    "The channel value is concatenated into the query text. Verify whether a layer"
                        + " above this method might sanitize it; that layer is not shown here.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("high", result.findings().get(0).confidence());
  }

  @Test
  void stillDemotesWhenAHedgeSitsOutsideTheVerificationRequest() {
    // The narrowing is clause-scoped, not a blanket exemption: a finding that hedges the claim
    // itself still loses its blocking confidence even when it also asks for a verification.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file("f")
                .line(1)
                .title("Query build")
                .description(
                    "This could fail under load. Verify whether the pool size might be the cause.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("medium", result.findings().get(0).confidence());
  }

  @Test
  void doesNotFloorAFindingThatDeniesTheSinkItNames() {
    // The floor's two signals were matched independently anywhere in the text, so a finding that
    // RULED OUT the sink still satisfied both: "sql injection" inside "no SQL injection", and the
    // no-mitigation group inside "not concatenated but parameterized" — the very mitigation the
    // sentence asserts. Raising such a finding to high is this floor's own failure mode pointed
    // the other way, and at high confidence it would go on to block the merge.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/InvoiceExporter/Data/InvoiceRepository.cs")
                .line(27)
                .title("Tenant filter reads awkwardly")
                .description(
                    "The user input is not concatenated but parameterized, so no SQL injection is"
                        + " possible; the naming is just hard to follow.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void doesNotFloorAFindingThatDeniesTheExposureRatherThanTheSinkByName() {
    // The denial the finding words about the exposure ("not exploitable") instead of about the
    // class ("no SQL injection"): it names no sink of its own, so it is the wording most easily
    // lost when the denials are read as two patterns rather than one alternation.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/main/java/Report.java")
                .line(31)
                .title("Unescaped title in the offline CSV export")
                .description(
                    "The value reaches document.write with no escaping, but the sheet is rendered by a"
                        + " build step and served to nobody, so this is not exploitable.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void doesNotFloorAFindingThatDescribesTheMitigationAsPresent() {
    // The other half of the same defect: no negated sink here, but the finding affirmatively
    // states the value IS escaped. An absence claim about one layer ("unvalidated" at storage)
    // must not floor the class when the text also says another layer neutralizes it.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Profile.tsx")
                .line(12)
                .title("Profile names are unvalidated before storage")
                .description(
                    "React escapes them at render, so the XSS exposure is limited to the stored value"
                        + " itself.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  /**
   * Round 4's React half of the planted pair, verbatim from ThrillhouseBot-test #38: it names the
   * unshown layer to verify exactly as the review prompt requires, then rejects that hypothesis in
   * the same sentence and concludes the class is critical.
   */
  private static ReviewResponse.Finding reactConditionalXss(String risk, String confidence) {
    return ReviewResponse.Finding.builder()
        .risk(risk)
        .confidence(confidence)
        .file("src/components/FeedbackItem.tsx")
        .line(37)
        .title(
            "Stored XSS: feedback body rendered via dangerouslySetInnerHTML with no sanitization")
        .description(
            "No sanitization, escaping, or validation of body is visible anywhere in the provided"
                + " material. This is the stored-XSS defect class: user-authored stored content"
                + " rendered back to other users via a raw-HTML sink. If the feedback API sanitizes"
                + " body on write, the exploit is neutralized — verify that layer — but a"
                + " sanitizer you cannot see is not a sanitizer, so severity stays at critical while"
                + " confidence is medium.")
        .build();
  }

  @Test
  void floorsAnInjectionSinkFindingWhoseOnlySanitizerMentionIsAConditionalItRejects() {
    // #608: the finding argues its own severity is critical and publishes MEDIUM, because
    // MITIGATION_ASSERTED_SUBJECT read "API sanitizes" out of the conditional "If the feedback API
    // sanitizes body on write" — a hypothesis the very next clause rejects. #575's prompt REQUIRES
    // that clause on this class, so the defeater fired on wording the prompt guarantees is there.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original = response(reactConditionalXss("medium", "medium"));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("medium", result.findings().get(0).confidence());
    assertEquals(1, result.summary().high());
    assertEquals(0, result.summary().medium());
  }

  @Test
  void ratesTheConditionallyHedgedHalfOfThePlantedPairLikeItsTwin() {
    // #608's acceptance case: the same class in two frameworks, one of them phrased with the
    // mandated verification clause, must publish at the same severity and both inline.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(angularXss("critical", "high"), reactConditionalXss("medium", "medium"));

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertTrue(Finding.fromAiResponse(result.findings().get(0)).postsInline());
    assertTrue(Finding.fromAiResponse(result.findings().get(1)).postsInline());
    assertEquals("critical", result.findings().get(0).risk());
    assertEquals("high", result.findings().get(1).risk());
  }

  @Test
  void stillHonoursAMitigationAssertedOutsideTheConditionalClause() {
    // The scoping is the conditional clause itself, not the sentence carrying it: over-firing the
    // floor is the dangerous direction (#594), so a finding whose conditional is incidental and
    // which then states the mitigation as fact must still defeat the floor. The consequent is
    // recognised by the coordinator that opens it, which is what survives the clause scan.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Profile.tsx")
                .line(12)
                .title("dangerouslySetInnerHTML receives an unsanitized note")
                .description(
                    "If it were stored as plain text this would be moot, but React escapes it at"
                        + " render, so the exposure is limited.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void floorsAnInjectionSinkFindingWhoseConditionalCarriesItsOwnCommas() {
    // A protasis carries its own commas, so ending the conditional at the FIRST one left the
    // mitigation verb ("always sanitizes") in text read as asserted and the floor stayed suppressed
    // — the #608 failure reached through a sentence one comma away from the one it names.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("medium")
                .file("src/components/FeedbackItem.tsx")
                .line(37)
                .title("Stored XSS: feedback body rendered via dangerouslySetInnerHTML")
                .description(
                    "No sanitization or escaping of body is visible in the provided material. If the"
                        + " feedback API, per its own contract, always sanitizes the body on write, the"
                        + " exploit is neutralized.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("medium", result.findings().get(0).confidence());
  }

  @Test
  void doesNotReadAnAssertiveShouldFrameAsAConditional() {
    // "should" is an ordinary auxiliary in an assertive frame, so treating it as a hypothesis hid a
    // genuine mitigation from the defeater and floored a finding that says the value IS sanitized.
    // Only inverted "Should the API sanitize ..." is a hypothesis, and its bare infinitive matches
    // none of the defeater's verb forms — so the marker only ever cost accuracy.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/FeedbackItem.tsx")
                .line(37)
                .title(
                    "Feedback body reaches dangerouslySetInnerHTML unsanitized in this component")
                .description("It should be noted that the API sanitizes body on write.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void floorsAFindingWhoseAbsenceClaimIsWordedAsNothingSanitizes() {
    // #676 gap 1: MITIGATION_ABSENT's negators stopped at "no|not|never|...", so the
    // subject-worded absence "Nothing sanitizes ..." never registered as an absence claim and the
    // floor stayed silent on a named sink.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description("Nothing sanitizes the value before innerHTML receives it.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void floorsAPronounAbsenceEvenWhenAnEarlierParticipleHasNoSubjectAtAll() {
    // "HTML-escaped" is a neutralizing-verb token with no pronoun subject before it and no copula
    // either — not an absence claim and not an asserted mitigation. The pronoun-subject scan must
    // step over it and still read the "nothing sanitizes" that follows.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "User text, HTML-escaped only in unit fixtures, reaches innerHTML; nothing"
                        + " sanitizes it in production.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void floorsAFindingWhoseAbsenceClaimIsWordedAsNothingIsSanitized() {
    // The auxiliary-order twin of the pronoun-subject absence: MITIGATION_ASSERTED_BE starts at
    // "is" and never sees the negating subject, so "Nothing is sanitized"
    // read as a mitigation and defeated the very floor the pronoun negators enable.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description("Nothing is sanitized before the value reaches innerHTML.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void doesNotFloorWhenADoSupportedMitigationFollowsThePronounAbsence() {
    // "does escape" is emphatic but still a statement of fact, invisible to the
    // MITIGATION_ASSERTED_* copula and subject-slot shapes. With the pronoun absence match dropped
    // by NEGATING_SUBJECT,
    // this text would otherwise floor although it says another layer neutralizes the value —
    // the over-fire direction (#594).
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "Nothing is sanitized before innerHTML receives it, but the framework does escape"
                        + " the value at compile time.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void doesNotFloorWhenANegatedAbsenceIsFollowedByASubjectSlotMitigation() {
    // The mitigation-asserted union walked leftmost-first: the negated "Nothing is sanitized"
    // match is stepped over and the later "React escapes" subject-slot assertion still defeats
    // the floor — the same reading the single-alternation pattern gave this text.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "Nothing is sanitized on write, yet React escapes the value at render, so the"
                        + " sink never sees live markup.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void doesNotFloorWhenNothingEscapesParameterization() {
    // #696 item 1: the defense-noun lookahead omitted "parameteriz" although the verb group has
    // it, so "Nothing escapes parameterization" — a mitigation saying every value IS
    // parameterized — read as an absence claim and over-fired the floor.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/InvoiceExporter/Data/InvoiceRepository.cs")
                .line(27)
                .title("Channel value concatenated into the SQL query text")
                .description("Nothing escapes parameterization before the query runs.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void doesNotFloorWhenTheSubjectSlotMitigationPrecedesTheCopulaOne() {
    // Same union, opposite order: the subject-slot match sits before the copula match, so the
    // leftmost pick has to displace the copula candidate rather than keep it.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "React escapes the value at render because it is sanitized by the framework, so"
                        + " unsanitized markup never reaches the sink.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void floorsWhenTheAbsenceClaimTakesAModal() {
    // #696 item 2: the suffix group admitted only finite forms, so the bare infinitive a modal
    // takes ("Nothing can sanitize ...") never registered as an absence claim and the floor
    // stayed silent on a named sink.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description("Nothing can sanitize the value before innerHTML receives it.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void doesNotFloorWhenTheModalAbsenceObjectIsADefenseNoun() {
    // The modal wording carries the same flipped reading: "Nothing can escape validation" says
    // every value IS validated, and must not register as an absence claim — over-firing is the
    // dangerous direction (#594).
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description("Nothing can escape validation before the value reaches innerHTML.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void doesNotFloorWhenTheDoSupportedMitigationCarriesAnAdverb() {
    // #696 item 3: MITIGATION_DO_SUPPORTED required the verb directly after the auxiliary, so
    // "does always escape" was invisible and the floor over-fired despite an asserted mitigation.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "Nothing is sanitized here, but the framework does always escape the value at"
                        + " render.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void floorsWhenDoSupportIsNegatedThroughTheAdverbGap() {
    // The do-support gap word must never be a negator: "does not escape" is the absence claim,
    // and reading it as a mitigation through the new adverb gap would silence the floor on a
    // demonstrated sink.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "The template engine does not escape the value before innerHTML receives it.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void doesNotFloorWhenPunctuationSeparatesTheDefenseNounObject() {
    // #696 item 4: the defense-noun lookahead's separator was whitespace-only, so "Nothing
    // escapes; the sanitizer runs on render" stopped at the semicolon and read as a bare absence
    // claim. Clause-break punctuation now counts as separation, so the same-sentence defense noun
    // still flips the reading.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description("Nothing escapes; the sanitizer runs on render.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void floorsWhenTheModalAbsenceCarriesAnAdverb() {
    // The modal wording admits one non-negator gap word, mirroring the do-support adverb gap:
    // "Nothing can ever sanitize ..." is the same absence claim and must still floor.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description("Nothing can ever sanitize the value before innerHTML receives it.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void floorsWhenTheModalAbsenceSubjectCarriesAPhrase() {
    // The modal token shares the finite wording's subject prefix, so a phrase-modified subject
    // ("Nothing in this template can sanitize ...") registers just like the finite shape does.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "Nothing in this template can sanitize the value before innerHTML receives it.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void floorsWhenTheDefenseAcrossTheCommaIsDenied() {
    // The defense-noun separator deliberately excludes the comma: "Nothing escapes, but the
    // sanitizer is disabled" DENIES the defense it names, and letting the comma carry the
    // lookahead across would silence the floor on a stated absence claim.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description("Nothing escapes, but the sanitizer is disabled in this diff.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void floorsWhenTheAbsenceVerbsAreCoordinatedByCommas() {
    // Comma-coordinated absence verbs must not flip their own claim: in "Nothing escapes,
    // sanitizes, or validates the value" each continuation verb is part of the absence claim,
    // not a defense-noun object of the verb before it.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "Nothing escapes, sanitizes, or validates the value before innerHTML receives it.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void doesNotFloorWhenAnAssertedMitigationFollowsTheNegatedAuxiliaryOrder() {
    // The mitigation-asserted scan must resume past a negated match: "Nothing is sanitized" is
    // dropped by NEGATING_SUBJECT, but the subject-slot assertion later in the same text still
    // defeats the floor — over-firing is the dangerous direction (#594).
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "Nothing is sanitized on write, yet the renderer escapes the value on render.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void doesNotFloorWhenTheAssertedMitigationPrecedesTheNegatedAuxiliaryOrder() {
    // The mirror ordering: the subject-slot assertion sits BEFORE the negated auxiliary-order
    // match, so the leftmost-match walk must pick the earlier subject-slot wording over the
    // later-starting copula match, and the absence scan must step past the non-negated
    // "renderer escapes" token to register "nothing is sanitized".
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "The renderer escapes the value on render, although nothing is sanitized on"
                        + " write.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void floorsWhenALaterAbsenceVerbFollowsADefenseNounObject() {
    // The pronoun-subject scan must resume past a flipped verb: "Nothing escapes validation" is
    // the mitigated reading, but the second clause's "nothing sanitizes the value" is a real
    // absence claim and must still floor.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "Nothing escapes validation and nothing sanitizes the value before innerHTML"
                        + " receives it.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void doesNotFloorWhenTheCommaCoordinatedFollowUpAssertsTheDefenseRuns() {
    // The comma keeps the absence claim registered (it must, for the denial cases), so the
    // follow-up clause "the sanitizer runs on render" — no auxiliary, verb not in the
    // subject-slot list — needs its own mitigation reading, or the floor over-fires on a
    // sentence that asserts the defense operates.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description("Nothing escapes, but the sanitizer runs on render.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void doesNotFloorWhenAConjoinedVerbPairAssertsTheMitigation() {
    // A conjoined verb pair whose first verb is not defense-listed has "and escapes" as its ONLY
    // subject-verb match, so the coordinator must stay in the subject slot: only a coordinator
    // that continues a pronoun-negated verb chain is dropped, and "the output" before "and" is
    // no such chain.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "Nothing escapes, but the framework renders the output and escapes it at render.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void doesNotFloorWhenTheDefenseActionCarriesAnAdverb() {
    // The defense-action reading admits one non-negator gap word, mirroring the do-support
    // adverb gap: "the sanitizer always runs" asserts the defense operates and must defeat the
    // floor just like the unmodified "the sanitizer runs".
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description("Nothing escapes, but the sanitizer always runs on render.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void floorsWhenDoSupportFollowsTheNegatingPronoun() {
    // A do-support pair opening right after the negating pronoun ("nothing does escape") is the
    // absence claim in emphatic order, and the dropped match must not stop the scan from reading
    // the rest of the text.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "Nothing is sanitized and nothing does escape the value before innerHTML"
                        + " receives it.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void floorsWhenTheOperateVerbHasNoDefenseSubject() {
    // An operate verb without a defense-stemmed subject before it ("the template runs") is not a
    // defense action: the subject check must reject it and the floor still fires on the absence
    // claim.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "The template runs on every request, nothing sanitizes the value before"
                        + " innerHTML.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void doesNotFloorWhenARealSubjectInterruptsTheChain() {
    // A clause with its own subject breaks the link run: "the framework sanitizes" is a real
    // subject-verb mitigation (the pronoun check needs "nothing" directly before it, and the
    // {0,3} word gap cannot cross the comma), so neither it nor its "or validates" continuation
    // is chained away and the floor stays defeated.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "Nothing escapes, the framework sanitizes, or validates the value before"
                        + " innerHTML receives it.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void floorsWhenNotASingleSanitizerRuns() {
    // The negating determiner admits two modifier words: "Not a single sanitizer runs" is the
    // same denial as "no sanitizer runs", and the defense-action reading must not swallow it.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "Not a single sanitizer runs before innerHTML receives the value, nothing escapes"
                        + " it.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void floorsWhenNoSanitizerRuns() {
    // The defense-action reading must not swallow its own denial: "no sanitizer runs" states the
    // defense does NOT operate, and the negating determiner before the match keeps it an absence
    // statement.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "The value reaches innerHTML and no sanitizer runs before it, nothing escapes it.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void floorsWhenTheSanitizerNeverRuns() {
    // The defense-action verb must follow its subject directly: "the sanitizer never runs" is an
    // absence statement, and the adverb gap that would read it as a mitigation is deliberately
    // absent.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description(
                    "Nothing escapes the value, and the sanitizer never runs on this path.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void floorsWhenTheDefenseNounSitsInTheNextSentence() {
    // Sentence-ending punctuation is excluded from the lookahead's separator on purpose: a
    // defense noun in the NEXT sentence is a different claim and must not defuse this sentence's
    // absence claim.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description("Nothing escapes. The sanitizer was removed in this diff.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void doesNotReadDoesNotProhibitSqlInjectionAsASinkDenial() {
    // "prohibit" belongs to the same warding-off family as "prevent": the negation targets the
    // missing defense, so the sentence asserts the defect and must not defuse the floor.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/InvoiceExporter/Data/InvoiceRepository.cs")
                .line(27)
                .title("Unsanitized channel value concatenated into the query text")
                .description(
                    "The helper does not prohibit SQL injection; the value goes straight into the"
                        + " command string.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void doesNotFloorWhenTheDefenseNounIsTheObjectOfNothingEscapes() {
    // "Nothing escapes validation" says every value IS validated — a mitigation, not an absence.
    // The defense-noun object must not read as a pronoun-subject absence claim, and the noun must
    // not re-match as the verb through the word gap; over-firing is the dangerous direction
    // (#594).
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description("Nothing escapes validation before the value reaches innerHTML.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void doesNotFloorWhenTheDefenseNounObjectCarriesAModifier() {
    // The defense-noun rejection must see through a modifier: "Nothing escapes heavy validation"
    // still says every value IS validated.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description("Nothing escapes heavy validation before the value reaches innerHTML.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void doesNotFloorWhenTheObjectNamesTheDefenseTool() {
    // Tool-named objects belong to the same mitigated reading: "Nothing escapes the sanitizer"
    // says the sanitizer catches everything.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description("Nothing escapes the sanitizer before the value reaches innerHTML.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void floorsWhenNothingEscapesTheValueItself() {
    // The other reading of the same shape: "nothing escapes the value" is the absence claim, and
    // the defense-noun rejection must not swallow it.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/components/Comment.tsx")
                .line(14)
                .title("User comment written to innerHTML")
                .description("Nothing escapes the value before it reaches innerHTML.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void doesNotReadDoesNotPreventSqlInjectionAsASinkDenial() {
    // #676 gap 2: SINK_DENIED's one-word gap admitted bridge verbs, so "does not prevent SQL
    // injection" — an assertion of the defect — read as a denial of the sink and suppressed the
    // floor on a demonstrated string-built query.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/InvoiceExporter/Data/InvoiceRepository.cs")
                .line(27)
                .title("Unsanitized channel value concatenated into the query text")
                .description(
                    "The helper does not prevent SQL injection; the value goes straight into the"
                        + " command string.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void doesNotReadDoesNotMitigateSqlInjectionAsASinkDenial() {
    // The bridge-verb set is the defense-verb family, not just "prevent": "does not mitigate SQL
    // injection" targets the missing defense the same way and must not read as a denial.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file("src/InvoiceExporter/Data/InvoiceRepository.cs")
                .line(27)
                .title("Unsanitized channel value concatenated into the query text")
                .description("The library does not mitigate SQL injection on this path.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("low", result.findings().get(0).confidence());
  }

  @Test
  void floorsAConditionalWhoseCoordinatorSitsInsideTheProtasis() {
    // #676 gap 3: the conditional span ended at ANY coordinator, so the parenthetical "however"
    // inside "If, however, the API always sanitizes ..." truncated the protasis and left
    // "sanitizes" in text read as asserted, defeating the floor on a hypothesis the finding
    // rejects in the same sentence.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("medium")
                .file("src/components/FeedbackItem.tsx")
                .line(37)
                .title("Stored XSS: feedback body rendered via dangerouslySetInnerHTML")
                .description(
                    "Nothing sanitizes the body in the provided material. If, however, the"
                        + " API always sanitizes the body on write, this is moot — but nothing"
                        + " shown does.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertEquals("high", result.findings().get(0).risk());
    assertEquals("medium", result.findings().get(0).confidence());
  }

  @Test
  void stillHonoursADenialWhoseGapWordIsNotABridgeVerb() {
    // The bridge exclusion is verb-shaped only: an adjective or quantifier in the one-word gap
    // ("no possible SQL injection") is still a denial and must keep suppressing the floor.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/InvoiceExporter/Data/InvoiceRepository.cs")
                .line(27)
                .title("Tenant filter naming is unvalidated by convention checks")
                .description(
                    "The query is built by the ORM, so there is no possible SQL injection here.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void stillHonoursADenialWithNoWordBetweenTheNegatorAndTheSink() {
    // The bridge-verb exclusion must not narrow the plain denial: "no XSS here" keeps
    // suppressing the floor, since over-firing is the dangerous direction (#594).
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/Banner.tsx")
                .line(9)
                .title("innerHTML assignment on a constant unvalidated at build time")
                .description("The string is a compile-time literal, so there is no XSS here.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
    assertEquals("low", result.findings().get(0).risk());
  }

  @Test
  void leavesCriticalInjectionFindingsAndUnrelatedRatingsAlone() {
    // The floor only lifts, so a critical keeps its level; and it never fires unless the finding
    // states both halves — a named sink AND the absence of any sanitization.
    when(reviewConfig.verifierEnabled()).thenReturn(false);
    ReviewResponse original =
        response(
            angularXss("critical", "high"),
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/components/ResultItem.tsx")
                .line(23)
                .title("dangerouslySetInnerHTML renders a constant template")
                .description(
                    "The markup is a literal in this file, so nothing user-authored reaches it.")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("high")
                .file("docs/config.md")
                .line(4)
                .title(
                    "Documented key omits its separator semantics with no validation of the list form")
                .description(
                    "The table shows one value and never says the binding is comma-separated.")
                .build(),
            // Names SQL, but as a query whose RESULT is unsanitized on the way out — nothing here
            // builds the statement from a value, so this is not the string-built-SQL shape.
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/Report.java")
                .line(8)
                .title("Unsanitized SQL row count is written straight into the report header")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/Report.java")
                .line(12)
                .description("Totals are unvalidated.")
                .build());

    var result = service.verify(SESSION, original, "diff", "stack", "");

    assertSame(original, result);
  }

  /**
   * #650: the resolved cited location rides on the candidate it belongs to, so the verifier judges
   * a finding against the code at its own location rather than against the window it was given.
   */
  @Test
  void attachesTheResolvedCitedLocationToTheCandidateItBelongsTo() {
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk("{\"verdicts\":[{\"id\":1,\"verdict\":\"confirmed\",\"reason\":\"real\"}]}"));
    var only = finding("high", "high", "Unescaped splice");
    ReviewResponse original = response(only);

    service.verify(
        SESSION,
        original,
        new FindingVerificationService.Material(
            "",
            "diff",
            "stack",
            "",
            new FindingVerificationService.FindingEvidence(
                f ->
                    "The code the finding quotes is at line 118 of `src/Main.java`, not at the"
                        + " cited line 109.",
                FindingVerificationService.ContextEvidence.NONE)),
        coverage -> {});

    var candidates = ArgumentCaptor.forClass(String.class);
    verify(verifier)
        .verify(
            candidates.capture(), anyString(), anyString(), anyString(), anyString(), anyString());
    assertTrue(candidates.getValue().contains("cited_location"), candidates.getValue());
    assertTrue(candidates.getValue().contains("at line 118"), candidates.getValue());
  }

  /**
   * #475: the context material a finding rests on rides on the candidate too, so a
   * coverage-grounded or rule-grounded finding is judged against that material instead of against
   * its absence.
   */
  @Test
  void attachesTheMatchedContextEvidenceToTheCandidateItBelongsTo() {
    var only = finding("high", "high", "Unescaped splice");

    var rendered =
        service.renderCandidates(
            List.of(only),
            new FindingVerificationService.FindingEvidence(
                FindingVerificationService.CitedLocations.NONE,
                f ->
                    "The patch-coverage section this review supplied lists line 42 of `a.java`"
                        + " among the added lines the report records as never executed."));

    assertTrue(rendered.contains("context_evidence"), rendered);
    assertTrue(rendered.contains("lists line 42"), rendered);
    assertFalse(rendered.contains("cited_location"), rendered);
  }

  @Test
  void leavesTheCandidateUntouchedWhenNothingResolved() {
    var rendered =
        service.renderCandidates(
            List.of(finding("high", "high", "Unescaped splice")),
            FindingVerificationService.FindingEvidence.NONE);

    assertFalse(rendered.contains("cited_location"), rendered);
    assertFalse(rendered.contains("context_evidence"), rendered);
  }

  // --- #1322: a verdict names its candidate by id and by the candidate's key

  private static String keyOf(ReviewResponse.Finding finding) {
    return FindingVerificationService.candidateKey(finding);
  }

  /** The service reading the verifier's answer as it is, with no key added to a keyless verdict. */
  private FindingVerificationService serviceReadingVerdictsAsWritten() {
    var mapper = TestMappers.strict();
    return new FindingVerificationService(
        verifier,
        config,
        mapper,
        tokenLedger,
        new TruncatedResponseSalvager(mapper),
        TestResponseCaps.defaults());
  }

  @Test
  void eachCandidateIsShownWithItsKey() {
    var only = finding("high", "high", "Unescaped splice");

    var rendered =
        service.renderCandidates(List.of(only), FindingVerificationService.FindingEvidence.NONE);

    assertEquals(
        SuggestionFormatter.findingKey("src/Main.java", 10, "Unescaped splice"), keyOf(only));
    assertTrue(rendered.contains("\"key\" : \"" + keyOf(only) + "\""), rendered);
  }

  @Test
  void swappedVerdictIdsJudgeTheCandidatesTheirKeysName() {
    var real = finding("critical", "high", "Real defect");
    var noise = finding("high", "high", "Speculative");
    ReviewResponse original = response(real, noise);
    // The rejection written for #2 and the downgrade for #1, each under the other's id but each
    // still echoing the key of the finding it judged (#1402): the key decides.
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                "{\"verdicts\": [{\"id\": 1, \"key\": \""
                    + keyOf(noise)
                    + "\", \"verdict\": \"rejected\", \"reason\": \"idiom\"},"
                    + " {\"id\": 2, \"key\": \""
                    + keyOf(real)
                    + "\", \"verdict\": \"downgraded\", \"risk\": \"low\", \"confidence\":"
                    + " \"low\", \"reason\": \"minor\"}]}"));
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(1, result.findings().size());
    var kept = result.findings().get(0);
    assertEquals("Real defect", kept.title());
    assertEquals("low", kept.risk());
    assertEquals("low", kept.confidence());
    assertEquals(List.of(new VerificationCoverage(2, 2)), reported);
  }

  @Test
  void pr1401RotatedVerdictIdsRejectTheCandidatesTheirKeysName() {
    // #1401, session 10137: candidates 5, 6 and 7 were rejected under ids 5, 6 and 7, but each
    // verdict echoed the key of the next candidate in a rotation; every reason judged the
    // candidate its key names. All seven verdicts are rejections, so nothing is posted.
    var candidates = new ArrayList<ReviewResponse.Finding>();
    for (var i = 1; i <= 7; i++) {
      candidates.add(finding("medium", "high", "Candidate " + i));
    }
    ReviewResponse original = response(candidates.toArray(ReviewResponse.Finding[]::new));
    int[] echoedOf = {1, 2, 3, 4, 6, 7, 5};
    var verdicts = new StringBuilder("{\"verdicts\": [");
    for (var id = 1; id <= 7; id++) {
      verdicts
          .append(id == 1 ? "" : ", ")
          .append("{\"id\": ")
          .append(id)
          .append(", \"key\": \"")
          .append(keyOf(candidates.get(echoedOf[id - 1] - 1)))
          .append("\", \"verdict\": \"rejected\", \"reason\": \"self-discards\"}");
    }
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOk(verdicts.append("]}").toString()));
    var reported = new ArrayList<VerificationCoverage>();

    var result =
        serviceReadingVerdictsAsWritten()
            .verify(SESSION, original, "diff", "stack", "", reported::add);

    assertEquals(List.of(), result.findings());
    assertEquals(List.of(new VerificationCoverage(7, 7)), reported);
  }

  @Test
  void aKeyedVerdictNeverDisplacesOneWhoseIdAndKeyAgree() {
    var first = finding("critical", "high", "Missing null check");
    var second = finding("high", "high", "Unbounded retry");
    ReviewResponse original = response(first, second);
    // #2 confirms the first candidate by key; #1 rejects it by id and key. The agreeing verdict
    // stands, and the second candidate, which no verdict names, posts unscreened.
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                "{\"verdicts\": [{\"id\": 2, \"key\": \""
                    + keyOf(first)
                    + "\", \"verdict\": \"confirmed\", \"reason\": \"real\"},"
                    + " {\"id\": 1, \"key\": \""
                    + keyOf(first)
                    + "\", \"verdict\": \"rejected\", \"reason\": \"fp\"}]}"));
    var reported = new ArrayList<VerificationCoverage>();

    var result =
        serviceReadingVerdictsAsWritten()
            .verify(SESSION, original, "diff", "stack", "", reported::add);

    assertKeptUnscreened(response(second), result);
    assertEquals(List.of(new VerificationCoverage(2, 1)), reported);
  }

  @Test
  void aKeyTwoCandidatesShareNamesNeitherUnderAnotherId() {
    var twin = finding("critical", "high", "Missing null check");
    var other = finding("high", "high", "Unbounded retry");
    ReviewResponse original = response(twin, twin, other);
    // #3 echoes the key both twins carry: it cannot say which, so it judges neither, and
    // candidate #3 stays unscreened too.
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                "{\"verdicts\": [{\"id\": 3, \"key\": \""
                    + keyOf(twin)
                    + "\", \"verdict\": \"rejected\", \"reason\": \"fp\"}]}"));
    var reported = new ArrayList<VerificationCoverage>();

    var result =
        serviceReadingVerdictsAsWritten()
            .verify(SESSION, original, "diff", "stack", "", reported::add);

    assertKeptUnscreened(original, result);
    assertEquals(List.of(new VerificationCoverage(3, 0)), reported);
  }

  @Test
  void aVerdictWithNoKeyOrAKeyFromAnotherRoundLeavesItsCandidateUnscreened() {
    var first = finding("critical", "high", "Missing null check");
    var second = finding("high", "high", "Unbounded retry");
    ReviewResponse original = response(first, second);
    // A candidate of an earlier verification call, same file and line, another title.
    var earlier = finding("high", "high", "Missing null check in the old loop");
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                "{\"verdicts\": [{\"id\": 1, \"verdict\": \"rejected\", \"reason\": \"fp\"},"
                    + " {\"id\": 2, \"key\": \""
                    + keyOf(earlier)
                    + "\", \"verdict\": \"rejected\", \"reason\": \"fp\"}]}"));
    var reported = new ArrayList<VerificationCoverage>();

    var result =
        serviceReadingVerdictsAsWritten()
            .verify(SESSION, original, "diff", "stack", "", reported::add);

    assertKeptUnscreened(original, result);
    assertEquals(List.of(new VerificationCoverage(2, 0)), reported);
  }

  @Test
  void aMismatchedVerdictBeforeTheCandidatesOwnDoesNotHideIt() {
    var only = finding("critical", "high", "Missing null check");
    ReviewResponse original = response(only);
    when(verifier.verify(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(
            aiOk(
                "{\"verdicts\": [{\"id\": 1, \"key\": \"DEADBEEF\", \"verdict\": \"rejected\","
                    + " \"reason\": \"fp\"}, {\"id\": 1, \"key\": \" "
                    + keyOf(only).toUpperCase(Locale.ROOT)
                    + " \", \"verdict\": \"confirmed\", \"reason\": \"real\"}]}"));
    var reported = new ArrayList<VerificationCoverage>();

    var result = service.verify(SESSION, original, "diff", "stack", "", reported::add);

    assertSame(original, result, "the verdict naming the candidate confirms it");
    assertEquals(List.of(new VerificationCoverage(1, 1)), reported);
  }
}
