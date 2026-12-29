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
package dev.thiagogonzaga.thrillhousebot.config;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

/**
 * Default profile: the merged PR summary and GitHub UX presentation flags default to {@code true},
 * except the Mermaid diagram, which stays off until the summary check is on by default. Asserted
 * through the resolved configuration rather than {@code @WithDefault} annotations alone, so the
 * {@code application.properties} wiring is covered too.
 */
@QuarkusTest
class UxDefaultsTest {

  @Inject ThrillhouseConfig config;

  @Test
  void uxAndPrSummaryPresentationFlagsAreOnByDefault() {
    var review = config.review();
    assertTrue(review.summaryRibbon().impactLine());
    assertTrue(review.agentNextSteps().enabled());
    assertTrue(review.hideOutdated().enabled());
    assertTrue(review.followUpSummary().enabled());
    assertTrue(review.largePrNudge().enabled());
    assertTrue(review.showEvidence());
    assertTrue(review.agentPromptEnabled());
    assertTrue(review.batchedInlineReviewEnabled());
  }

  @Test
  void theDiagramIsOffByDefault() {
    assertFalse(config.review().diagram().enabled());
  }
}
