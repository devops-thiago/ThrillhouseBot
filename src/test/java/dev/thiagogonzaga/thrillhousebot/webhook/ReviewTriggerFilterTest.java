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
package dev.thiagogonzaga.thrillhousebot.webhook;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.review.ReviewSkipReason;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class ReviewTriggerFilterTest {

  @Test
  void theDraftFilterAloneSkipsADraftOnlyWhenDraftsAreSkipped() {
    var skipping = new ReviewTriggerFilter(true, List.of(), List.of(), List.of(), List.of());
    var reviewing = new ReviewTriggerFilter(false, List.of(), List.of(), List.of(), List.of());

    assertTrue(skipping.skipsDrafts());
    assertEquals(
        skipping.skipReason(pr("main", true)), skipping.draftSkipReason(true), "the same skip");
    assertEquals(ReviewSkipReason.DRAFT, skipping.draftSkipReason(true).orElseThrow().reason());
    assertTrue(skipping.draftSkipReason(false).isEmpty());
    assertFalse(reviewing.skipsDrafts());
    assertTrue(reviewing.draftSkipReason(true).isEmpty());
  }

  @Test
  void shouldReviewEveryPrWithDefaultConfig() {
    var filter = filter(false, List.of(), List.of(), List.of(), List.of());

    assertTrue(filter.skipReason(pr("main", false)).isEmpty());
    assertTrue(filter.skipReason(pr("main", true)).isEmpty(), "drafts review by default");
    assertTrue(filter.skipReason(pr("release/1.0", false, "wip")).isEmpty());
  }

  @Test
  void shouldReviewWhenPayloadHasNoLabelsField() {
    var filter = filter(false, List.of(), List.of(), List.of(), List.of());
    var pr = new WebhookPayload.PullRequest(1, "t", null, base("main"), null, "", false, null);

    assertTrue(filter.skipReason(pr).isEmpty());
  }

  @Test
  void suppliedLabelsReplaceThePayloadsForTheLabelGates() {
    var filter = filter(false, List.of(), List.of("dependencies"), List.of(), List.of());

    var skip = filter.skipReason(pr("main", false), () -> List.of("Dependencies"));

    assertEquals(ReviewSkipReason.EXCLUDED_LABEL, skip.orElseThrow().reason());
  }

  @Test
  void suppliedLabelsAreNotAskedForWithoutALabelGateOrOnAnEarlierSkip() {
    Supplier<List<String>> unread =
        () -> {
          throw new AssertionError("labels read without a label gate deciding");
        };

    assertTrue(
        filter(false, List.of(), List.of(), List.of(), List.of())
            .skipReason(pr("main", false), unread)
            .isEmpty());
    assertEquals(
        ReviewSkipReason.DRAFT,
        filter(true, List.of(), List.of("dependencies"), List.of(), List.of())
            .skipReason(pr("main", true), unread)
            .orElseThrow()
            .reason());
  }

  @Test
  void labelGatesAloneApplyToAnyLabelSet() {
    var excluding = filter(false, List.of(), List.of("dependencies"), List.of(), List.of());
    var requiring = filter(false, List.of("ai-review"), List.of(), List.of(), List.of());
    var none = filter(false, List.of(), List.of(), List.of("main"), List.of());

    assertTrue(excluding.hasLabelGates());
    assertTrue(requiring.hasLabelGates());
    assertFalse(none.hasLabelGates());
    assertEquals(
        ReviewSkipReason.EXCLUDED_LABEL,
        excluding.labelSkipReason(Arrays.asList(null, " dependencies ")).orElseThrow().reason());
    assertTrue(excluding.labelSkipReason(null).isEmpty());
    assertEquals(
        ReviewSkipReason.MISSING_REQUIRED_LABEL,
        requiring.labelSkipReason(List.of("java")).orElseThrow().reason());
    assertTrue(requiring.labelSkipReason(List.of("AI-Review")).isEmpty());
    assertTrue(none.labelSkipReason(List.of("anything")).isEmpty());
  }

  @Test
  void shouldReturnEmptyForNullPullRequest() {
    var filter = filter(true, List.of("ai"), List.of("wip"), List.of("main"), List.of("dev"));

    assertTrue(filter.skipReason(null).isEmpty());
  }

  @Test
  void shouldSkipDraftWhenConfigured() {
    var filter = filter(true, List.of(), List.of(), List.of(), List.of());

    assertTrue(filter.skipReason(pr("main", true)).isPresent());
    assertTrue(filter.skipReason(pr("main", false)).isEmpty());
  }

  @Test
  void shouldRequireAtLeastOneRequiredLabel() {
    var filter = filter(false, List.of("ai-review"), List.of(), List.of(), List.of());

    assertTrue(filter.skipReason(pr("main", false)).isPresent(), "no labels -> skip");
    assertTrue(filter.skipReason(pr("main", false, "other")).isPresent());
    assertTrue(filter.skipReason(pr("main", false, "ai-review")).isEmpty());
    assertTrue(filter.skipReason(pr("main", false, "other", "ai-review")).isEmpty());
  }

  @Test
  void shouldMatchLabelsCaseInsensitively() {
    var filter = filter(false, List.of("AI-Review"), List.of("No-AI"), List.of(), List.of());

    assertTrue(filter.skipReason(pr("main", false, "ai-review")).isEmpty());
    assertTrue(filter.skipReason(pr("main", false, "no-ai")).isPresent());
  }

  @Test
  void shouldSkipWhenExcludedLabelPresent() {
    var filter = filter(false, List.of(), List.of("no-ai-review"), List.of(), List.of());

    assertTrue(filter.skipReason(pr("main", false, "no-ai-review")).isPresent());
    assertTrue(filter.skipReason(pr("main", false, "other")).isEmpty());
  }

  @Test
  void shouldLetExcludedLabelWinOverRequiredLabel() {
    var filter = filter(false, List.of("ai-review"), List.of("hold"), List.of(), List.of());

    assertTrue(filter.skipReason(pr("main", false, "ai-review", "hold")).isPresent());
  }

  @Test
  void shouldIgnoreLabelsWithBlankOrMissingNames() {
    var filter = filter(false, List.of("ai-review"), List.of(), List.of(), List.of());

    assertTrue(filter.skipReason(pr("main", false, "ai-review", null, "  ")).isEmpty());
    assertTrue(filter.skipReason(pr("main", false, null, "  ")).isPresent());
  }

  @Test
  void shouldAllowOnlyMatchingBaseBranches() {
    var filter = filter(false, List.of(), List.of(), List.of("main", "release/*"), List.of());

    assertTrue(filter.skipReason(pr("main", false)).isEmpty());
    assertTrue(filter.skipReason(pr("release/1.2", false)).isEmpty());
    assertTrue(filter.skipReason(pr("feature/x", false)).isPresent());
  }

  @Test
  void shouldTreatStarAsSegmentBoundButDoubleStarAsCrossingSlashes() {
    var singleStar = filter(false, List.of(), List.of(), List.of("*"), List.of());
    assertTrue(singleStar.skipReason(pr("main", false)).isEmpty());
    assertTrue(
        singleStar.skipReason(pr("feature/foo", false)).isPresent(), "'*' must not cross '/'");

    var doubleStar = filter(false, List.of(), List.of(), List.of("**"), List.of());
    assertTrue(doubleStar.skipReason(pr("main", false)).isEmpty());
    assertTrue(doubleStar.skipReason(pr("feature/foo", false)).isEmpty(), "'**' spans '/'");
  }

  @Test
  void shouldSkipIgnoredBaseBranches() {
    var filter = filter(false, List.of(), List.of(), List.of(), List.of("dependabot/**"));

    assertTrue(filter.skipReason(pr("dependabot/npm/lodash", false)).isPresent());
    assertTrue(filter.skipReason(pr("main", false)).isEmpty());
  }

  @Test
  void shouldLetIgnoredBaseBranchWinOverAllowlist() {
    var filter = filter(false, List.of(), List.of(), List.of("**"), List.of("legacy"));

    assertTrue(filter.skipReason(pr("legacy", false)).isPresent());
    assertTrue(filter.skipReason(pr("main", false)).isEmpty());
  }

  @Test
  void shouldSkipWhenBaseBranchMissingAndAllowlistSet() {
    var filter = filter(false, List.of(), List.of(), List.of("main"), List.of());
    var pr = new WebhookPayload.PullRequest(1, "t", null, null, null, "", false, List.of());

    assertTrue(filter.skipReason(pr).isPresent());
  }

  @Test
  void shouldSkipWhenBaseBranchIsUnusableAndAllowlistSet() {
    var filter = filter(false, List.of(), List.of(), List.of("main"), List.of());

    assertTrue(filter.skipReason(pr("   ", false)).isPresent());
    assertTrue(filter.skipReason(pr("x" + ((char) 0) + "y", false)).isPresent());
  }

  @Test
  void shouldIgnoreBlankConfigEntries() {
    var filter = filter(false, List.of(""), List.of("  "), List.of(""), List.of(" "));

    assertTrue(filter.skipReason(pr("anything", false)).isEmpty());
    assertTrue(filter.skipReason(pr("anything", false, "anything")).isEmpty());
  }

  @Test
  void shouldIgnoreNullConfigEntriesAndInvalidGlobs() {
    var filter =
        filter(
            false,
            Arrays.asList("ai-review", null, "  "),
            List.of(),
            Arrays.asList("main", "[unclosed", null),
            List.of());

    assertTrue(filter.skipReason(pr("main", false, "ai-review")).isEmpty());
    assertTrue(filter.skipReason(pr("main", false)).isPresent(), "missing required label");
    assertTrue(filter.skipReason(pr("other", false, "ai-review")).isPresent(), "base not allowed");
  }

  @Test
  void shouldTreatNullConfigListsAsNoFilter() {
    var filter = filter(false, null, null, null, null);

    assertTrue(filter.skipReason(pr("anything", false, "whatever")).isEmpty());
  }

  @Test
  void shouldApplyFiltersFromConfig() {
    var filter =
        new ReviewTriggerFilter(
            config(true, List.of("ai"), List.of("wip"), List.of("main"), List.of("legacy")));

    assertTrue(filter.skipReason(pr("main", true)).isPresent(), "draft");
    assertTrue(filter.skipReason(pr("legacy", false, "ai")).isPresent(), "ignored base branch");
    assertTrue(filter.skipReason(pr("main", false, "wip", "ai")).isPresent(), "excluded label");
    assertTrue(filter.skipReason(pr("main", false)).isPresent(), "missing required label");
    assertTrue(filter.skipReason(pr("main", false, "ai")).isEmpty(), "all gates satisfied");
  }

  @Test
  void shouldReviewEverythingWhenConfigOptionalsAreEmpty() {
    var filter = new ReviewTriggerFilter(config(false, null, null, null, null));

    assertTrue(filter.skipReason(pr("anything", true, "wip")).isEmpty());
  }

  /** Builds a config; null list args become {@link Optional#empty()} (the unset-env case). */
  private static ThrillhouseConfig config(
      boolean skipDrafts,
      List<String> required,
      List<String> excluded,
      List<String> baseBranches,
      List<String> ignoredBaseBranches) {
    var cfg = mock(ThrillhouseConfig.class);
    var webhook = mock(ThrillhouseConfig.WebhookConfig.class);
    var triggers = mock(ThrillhouseConfig.WebhookConfig.TriggerFilters.class);
    when(cfg.webhook()).thenReturn(webhook);
    when(webhook.triggers()).thenReturn(triggers);
    when(triggers.skipDrafts()).thenReturn(skipDrafts);
    when(triggers.requiredLabels()).thenReturn(Optional.ofNullable(required));
    when(triggers.excludedLabels()).thenReturn(Optional.ofNullable(excluded));
    when(triggers.baseBranches()).thenReturn(Optional.ofNullable(baseBranches));
    when(triggers.ignoredBaseBranches()).thenReturn(Optional.ofNullable(ignoredBaseBranches));
    return cfg;
  }

  @Test
  void anExcludedAuthorIsSkippedWhateverItsLabels() {
    var filter =
        new ReviewTriggerFilter(
            false, List.of(), List.of(), List.of(), List.of(), List.of(" Dependabot[bot] "));
    Supplier<List<String>> unread =
        () -> {
          throw new AssertionError("an author skip must not read the labels");
        };

    var skip = filter.skipReason(by("dependabot[bot]", "ai-review"), unread);

    assertEquals(ReviewSkipReason.EXCLUDED_AUTHOR, skip.orElseThrow().reason());
    assertTrue(skip.orElseThrow().detail().contains("dependabot[bot]"));
    assertTrue(filter.skipReason(by("octocat")).isEmpty());
  }

  @Test
  void noAuthorIsSkippedWhenNoneIsExcludedOrThePayloadHasNoAuthor() {
    var unset = filter(false, List.of(), List.of(), List.of(), List.of());
    var excluding =
        new ReviewTriggerFilter(
            false, List.of(), List.of(), List.of(), List.of(), List.of("dependabot[bot]"));

    assertTrue(unset.skipReason(by("dependabot[bot]")).isEmpty());
    assertTrue(excluding.skipReason(pr("main", false)).isEmpty(), "no user in the payload");
    assertTrue(excluding.skipReason(by(null)).isEmpty(), "no login in the payload");
  }

  private static WebhookPayload.PullRequest by(String login, String... labels) {
    var labelList = new ArrayList<WebhookPayload.Label>();
    for (String name : labels) {
      labelList.add(new WebhookPayload.Label(name));
    }
    return new WebhookPayload.PullRequest(
        1, "Test PR", null, base("main"), new WebhookPayload.User(login, 1), "", false, labelList);
  }

  private static ReviewTriggerFilter filter(
      boolean skipDrafts,
      List<String> required,
      List<String> excluded,
      List<String> baseBranches,
      List<String> ignoredBaseBranches) {
    return new ReviewTriggerFilter(
        skipDrafts, required, excluded, baseBranches, ignoredBaseBranches);
  }

  private static WebhookPayload.PullRequest pr(String baseRef, boolean draft, String... labels) {
    var labelList = new ArrayList<WebhookPayload.Label>();
    for (String name : labels) {
      labelList.add(new WebhookPayload.Label(name));
    }
    return new WebhookPayload.PullRequest(
        1, "Test PR", null, base(baseRef), null, "", draft, labelList);
  }

  private static WebhookPayload.Base base(String ref) {
    return new WebhookPayload.Base("sha", ref);
  }
}
