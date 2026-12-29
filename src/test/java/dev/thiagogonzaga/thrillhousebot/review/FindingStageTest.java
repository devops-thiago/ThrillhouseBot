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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.PromptInputs;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenCounter;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the {@link FindingStage}s that do more than hand the response to a collaborator.
 */
class FindingStageTest {

  private static final PromptInputs INPUTS =
      PromptInputs.builder()
          .diff("fenced diff")
          .prContext("pr ctx")
          .projectStack("stack")
          .relatedTests("tests")
          .previousFindings("prior")
          .build();

  private final ReviewSession session =
      ReviewSession.create(TestScopes.scope("owner/repo"), "owner/repo", 7, "PR", "sha");
  private final ReviewEvidence evidence = mock(ReviewEvidence.class);
  private final ReviewResponse raw = response(finding("raw"));
  private final DiffBudgetPlanner.BudgetPlan plan =
      DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();

  @Test
  void theStartingContextHasNoEvidenceAndNoCandidates() {
    var context = start();

    assertSame(raw, context.response());
    assertSame(FindingVerificationService.FindingEvidence.NONE, context.attached());
    assertNull(context.candidates());
  }

  @Test
  void theCopiedNumberStageStripsQuotesCheckedAgainstTheCallsDiff() {
    var source = "### a.java (added, +1 -0)\n```diff\n@@ -0,0 +1,1 @@\n+x\n```\n";
    var copiedQuote =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("high")
            .file("a.java")
            .line(1)
            .title("t")
            .description("d")
            .suggestionOld("1 +x")
            .suggestionNew("1 +y")
            .build();
    var status = new ReviewResponse.PreviousFindingStatus(1, "resolved", "n");
    var verdict = new ReviewResponse.CriterionVerdict("c", "met", "e");
    var closed = finding("closed");
    var response =
        ReviewResponse.builder()
            .findings(List.of(copiedQuote, finding("plain")))
            .previousFindingsStatus(List.of(status))
            .closedEarlierRound(List.of(closed))
            .linkedIssueCriteria(List.of(verdict))
            .build();

    var next =
        new CopiedNumberStage()
            .apply(ScreeningContext.start(session, response, source, INPUTS, plan, evidence));

    var findings = next.response().findings();
    assertEquals("x", findings.get(0).suggestionOld());
    assertEquals("y", findings.get(0).suggestionNew());
    assertSame(response.findings().get(1), findings.get(1));
    assertEquals(List.of(status), next.response().previousFindingsStatus());
    assertEquals(List.of(closed), next.response().closedEarlierRound());
    assertEquals(List.of(verdict), next.response().linkedIssueCriteria());
  }

  @Test
  void theCopiedNumberStageLeavesTheContextAloneWhenNothingWasCopied() {
    var stage = new CopiedNumberStage();
    var context = start();
    assertSame(context, stage.apply(context), "no quote carries a number");

    var empty = ScreeningContext.start(session, response(), "### a.java\n", INPUTS, plan, evidence);
    assertSame(empty, stage.apply(empty), "no findings");
    for (var source : new String[] {null, " "}) {
      var noSource = ScreeningContext.start(session, raw, source, INPUTS, plan, evidence);
      assertSame(noSource, stage.apply(noSource), "no diff to check against");
    }
  }

  @Test
  void theEvidenceStageResolvesEvidenceForTheFindingsAsTheyStand() {
    var attached = mock(FindingVerificationService.FindingEvidence.class);
    when(evidence.forFindings(raw.findings())).thenReturn(attached);

    var next = new EvidenceStage().apply(start());

    assertSame(attached, next.attached());
    assertSame(raw, next.response(), "the findings themselves are left alone");
  }

  @Test
  void theRejectionScreenStageKeepsOnlyWhatThisHeadHasNotRejected() {
    var memory = mock(VerifierRejectionMemory.class);
    var kept = response();
    when(memory.withoutRejectionsOnThisHead(session, raw)).thenReturn(kept);

    var next = new RejectionScreenStage(memory).apply(start());

    assertSame(kept, next.response());
  }

  @Test
  void theVerificationStageSendsTheResponseAndRecordsItAsTheCandidates() {
    var verification = mock(FindingVerificationService.class);
    var budgetPlanner = mock(DiffBudgetPlanner.class);
    when(budgetPlanner.perCallInputBudget()).thenReturn(Integer.MAX_VALUE);
    var verified = response(finding("verified"));
    when(verification.verify(anyLong(), any(), any(), any()))
        .thenAnswer(
            inv -> {
              Consumer<VerificationCoverage> sink = inv.getArgument(3);
              sink.accept(new VerificationCoverage(1, 1));
              return verified;
            });
    var attached = mock(FindingVerificationService.FindingEvidence.class);

    var next =
        new VerificationStage(verification, budgetPlanner, new TokenCounter())
            .apply(start().withAttached(attached));

    verify(verification)
        .verify(
            eq(ReviewTokenLedger.keyFor(session)),
            eq(raw),
            eq(
                new FindingVerificationService.Material(
                    "pr ctx", "fenced diff", "stack", "prior", attached)),
            any());
    assertSame(verified, next.response());
    assertSame(raw, next.candidates());
    assertEquals(new VerificationCoverage(1, 1), plan.verificationCoverage());
  }

  @Test
  void theRememberStageRemembersTheVerdictsAgainstTheCandidatesSent() {
    var memory = mock(VerifierRejectionMemory.class);
    var verified = response(finding("verified"));
    var context = start().withVerified(verified);

    var next = new RememberVerdictsStage(memory).apply(context);

    verify(memory).remember(session, raw.findings(), verified.findings());
    assertSame(context, next);
  }

  private ScreeningContext start() {
    return ScreeningContext.start(session, raw, "### a.java\n+x\n", INPUTS, plan, evidence);
  }

  private static ReviewResponse.Finding finding(String title) {
    return ReviewResponse.Finding.builder()
        .risk("medium")
        .confidence("high")
        .file("a.java")
        .line(1)
        .title(title)
        .description("desc")
        .suggestionOld("old line")
        .suggestionNew("new line")
        .build();
  }

  private static ReviewResponse response(ReviewResponse.Finding... findings) {
    return ReviewResponse.builder().findings(List.of(findings)).build();
  }
}
