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

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiReviewService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.review.ai.SummaryVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenCounter;
import dev.thiagogonzaga.thrillhousebot.review.ai.TruncatedResponseSalvager;

/**
 * Builds a {@link FindingPipeline} and its {@link SummaryCall} from one set of collaborators, as
 * CDI wires them: the two share the model service, the planner, the ledger and the salvager, so a
 * test that stubs one of those stubs it for both.
 */
final class FindingPipelines {

  private FindingPipelines() {}

  static FindingPipeline of(
      AiReviewService aiReviewService,
      FindingScreen findingScreen,
      FindingDeduplicator deduplicator,
      FollowUpAnalyzer followUpAnalyzer,
      ObjectMapper mapper,
      BotIdentity botIdentity,
      DiffBudgetPlanner budgetPlanner,
      TokenCounter tokenCounter,
      ReviewTokenLedger tokenLedger,
      TruncatedResponseSalvager salvager,
      ReviewDimensionRouter dimensionRouter,
      SecurityScan securityScan,
      SummaryVerificationService summaryVerification,
      ModelRouter modelRouter) {
    return new FindingPipeline(
        aiReviewService,
        findingScreen,
        deduplicator,
        followUpAnalyzer,
        botIdentity,
        budgetPlanner,
        tokenLedger,
        salvager,
        dimensionRouter,
        securityScan,
        new SummaryCall(
            aiReviewService,
            summaryVerification,
            mapper,
            botIdentity,
            budgetPlanner,
            tokenCounter,
            tokenLedger,
            salvager),
        modelRouter);
  }
}
