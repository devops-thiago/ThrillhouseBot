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

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ReviewCiReadingsTest {

  @Mock private CiStatusEvaluator evaluator;
  @Mock private CiStatusEvaluator.CiEvaluation evaluation;
  @Mock private CiFailureContextResolver ciFailureContext;
  @Mock private StaticAnalysisContextResolver staticAnalysis;
  @Mock private VerdictBuilder verdictBuilder;

  @Test
  void shouldReadCiOnTheReviewExecutor() {
    var executor = Executors.newSingleThreadExecutor();
    when(evaluator.evaluate("Bearer token", "owner", "repo", "sha", "main")).thenReturn(evaluation);
    var readings = readings(executor);

    try {
      assertSame(evaluation, readings.start("Bearer token", request()).join());
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void shouldReadCiInlineWhenTheExecutorHasAlreadyShutDown() {
    var shutDown = mock(ExecutorService.class);
    doThrow(new RejectedExecutionException("shut down")).when(shutDown).execute(any());
    when(evaluator.evaluate("Bearer token", "owner", "repo", "sha", "main")).thenReturn(evaluation);

    var future = readings(shutDown).start("Bearer token", request());

    assertTrue(future.isDone());
    assertSame(evaluation, future.join());
  }

  private ReviewCiReadings readings(ExecutorService executor) {
    return new ReviewCiReadings(
        evaluator, ciFailureContext, staticAnalysis, verdictBuilder, executor);
  }

  private static ReviewOrchestrator.ReviewRequest request() {
    return ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 42)
        .commitSha("sha")
        .baseRef("main")
        .prTitle("title")
        .defaultBranch("main")
        .installationId(1L)
        .repositoryId(TestScopes.REPOSITORY_ID)
        .build();
  }
}
