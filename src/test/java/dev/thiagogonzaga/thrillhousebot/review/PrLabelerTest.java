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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubLabelClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubTokenReads;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class PrLabelerTest {

  @Mock private ThrillhouseConfig config;
  @Mock private ThrillhouseConfig.ReviewConfig reviewConfig;
  @Mock private ThrillhouseConfig.LabelsConfig labelsConfig;
  @Mock private GitHubLabelClient labelClient;
  @Mock private GitHubTokenReads reads;
  @Mock private GitHubCommentClient commentClient;

  private PrLabeler labeler;

  @BeforeEach
  void setUp() {
    labeler = labelerFor(BotIdentity.of("thrillhousebot[bot]"));
    lenient().when(config.review()).thenReturn(reviewConfig);
    lenient().when(reviewConfig.labels()).thenReturn(labelsConfig);
    lenient().when(labelsConfig.enabled()).thenReturn(true);
    lenient().when(labelsConfig.apply()).thenReturn(true);
    lenient().when(labelsConfig.allowCreate()).thenReturn(false);
    lenient().when(labelsConfig.maxLabels()).thenReturn(3);
  }

  private PrLabeler labelerFor(BotIdentity identity) {
    return new PrLabeler(config, labelClient, reads, commentClient, identity);
  }

  private static GitHubLabelClient.Label label(String name) {
    return new GitHubLabelClient.Label(name, null, "ededed");
  }

  private static GitHubLabelClient.Label label(String name, String description) {
    return new GitHubLabelClient.Label(name, description, "ededed");
  }

  private PrLabeler.LabelRequest request(
      boolean firstReview, List<String> suggested, List<GitHubLabelClient.Label> existing) {
    return new PrLabeler.LabelRequest("token", "octo", "repo", 7, firstReview, suggested, existing);
  }

  @Test
  void labelRequestShouldNormalizeNullCollectionsToEmpty() {
    var req = new PrLabeler.LabelRequest("t", "o", "r", 1, true, null, null);
    assertTrue(req.suggested().isEmpty());
    assertTrue(req.existing().isEmpty());
  }

  @Test
  void addLabelsRequestShouldNormalizeNullLabelsToEmpty() {
    var req = new GitHubLabelClient.AddLabelsRequest(null);
    assertTrue(req.labels().isEmpty());
  }

  /** A custom App names itself in the labels comment and on a label it creates. */
  @Test
  void aCustomLoginNamesItselfInTheLabelsItSuggestsAndCreates() {
    var acme = labelerFor(BotIdentity.of("acme-reviewer[bot]"));
    when(labelsConfig.allowCreate()).thenReturn(true);

    acme.applyOrSuggest(request(false, List.of("area/api"), List.of()));
    when(labelsConfig.apply()).thenReturn(false);
    acme.applyOrSuggest(request(true, List.of("bug"), List.of(label("bug"))));

    var created = ArgumentCaptor.forClass(GitHubLabelClient.CreateLabelRequest.class);
    verify(labelClient)
        .createLabel(eq("token"), anyString(), eq("octo"), eq("repo"), created.capture());
    assertEquals("Added by Acme-reviewer", created.getValue().description());
    var comment = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("octo"), eq("repo"), eq(7), comment.capture());
    assertEquals(
        """
        🏷️ **Suggested labels:** `bug`

        *Set `thrillhousebot.review.labels.apply=true` to have Acme-reviewer add these \
        automatically.*""",
        comment.getValue().body());
  }

  @Test
  void allowNewLabelsShouldReflectConfig() {
    assertFalse(labeler.allowNewLabels());
    when(labelsConfig.allowCreate()).thenReturn(true);
    assertTrue(labeler.allowNewLabels());
  }

  @Nested
  class Reconcile {

    @Test
    void aBlockedLabelIsNeverAppliedOrCreatedInAnyCasing() {
      when(labelsConfig.blocked()).thenReturn(Optional.of(List.of("review")));
      when(labelsConfig.allowCreate()).thenReturn(true);

      var resolved =
          labeler.reconcile(
              List.of("REVIEW", " review ", "bug", "area/api"),
              List.of(label("bug"), label("Review")));

      assertEquals(List.of("bug", "area/api"), resolved);
    }

    @Test
    void withNothingBlockedEverySuggestionIsConsidered() {
      when(labelsConfig.blocked()).thenReturn(Optional.empty());

      assertEquals(
          List.of("review"), labeler.reconcile(List.of("review"), List.of(label("review"))));
    }

    @Test
    void shouldMatchCaseInsensitivelyAndKeepRepoCasing() {
      var resolved =
          labeler.reconcile(
              List.of("Bug", "ENHANCEMENT"), List.of(label("bug"), label("enhancement")));
      assertEquals(List.of("bug", "enhancement"), resolved);
    }

    @Test
    void shouldDropSuggestionsNotInTheRepoWhenCreateDisabled() {
      var resolved = labeler.reconcile(List.of("bug", "made-up"), List.of(label("bug")));
      assertEquals(List.of("bug"), resolved);
    }

    @Test
    void shouldKeepUnmatchedSuggestionsWhenCreateEnabled() {
      when(labelsConfig.allowCreate()).thenReturn(true);
      var resolved = labeler.reconcile(List.of("bug", "area/api"), List.of(label("bug")));
      assertEquals(List.of("bug", "area/api"), resolved);
    }

    @Test
    void shouldCapAtMaxLabels() {
      when(labelsConfig.maxLabels()).thenReturn(2);
      var resolved =
          labeler.reconcile(List.of("a", "b", "c"), List.of(label("a"), label("b"), label("c")));
      assertEquals(List.of("a", "b"), resolved);
    }

    @Test
    void shouldDeduplicateSuggestions() {
      var resolved = labeler.reconcile(List.of("bug", "BUG", " bug "), List.of(label("bug")));
      assertEquals(List.of("bug"), resolved);
    }

    @Test
    void shouldIgnoreBlankAndNullSuggestions() {
      var resolved =
          labeler.reconcile(java.util.Arrays.asList("bug", "", null), List.of(label("bug")));
      assertEquals(List.of("bug"), resolved);
    }

    @Test
    void shouldReturnEmptyForNoSuggestions() {
      assertTrue(labeler.reconcile(List.of(), List.of(label("bug"))).isEmpty());
      assertTrue(labeler.reconcile(null, List.of(label("bug"))).isEmpty());
    }

    @Test
    void shouldDropEverythingWhenExistingIsNullAndCreateDisabled() {
      assertTrue(labeler.reconcile(List.of("bug"), null).isEmpty());
    }

    @Test
    void shouldIgnoreExistingLabelsWithNullOrBlankNames() {
      var resolved =
          labeler.reconcile(
              List.of("bug"), java.util.Arrays.asList(label(null), label(" "), label("bug")));
      assertEquals(List.of("bug"), resolved);
    }
  }

  @Nested
  class ApplyOrSuggest {

    @Test
    void shouldDoNothingWhenDisabled() {
      when(labelsConfig.enabled()).thenReturn(false);
      labeler.applyOrSuggest(request(true, List.of("bug"), List.of(label("bug"))));
      verifyNoInteractions(labelClient, commentClient);
    }

    @Test
    void shouldDoNothingWhenNoLabelMatches() {
      labeler.applyOrSuggest(request(true, List.of("nope"), List.of(label("bug"))));
      verifyNoInteractions(labelClient, commentClient);
    }

    @Test
    void shouldAddLabelsInApplyMode() {
      labeler.applyOrSuggest(request(false, List.of("Bug"), List.of(label("bug"))));

      var captor = ArgumentCaptor.forClass(GitHubLabelClient.AddLabelsRequest.class);
      verify(labelClient)
          .addLabels(eq("token"), anyString(), eq("octo"), eq("repo"), eq(7), captor.capture());
      assertEquals(List.of("bug"), captor.getValue().labels());
      verifyNoInteractions(commentClient);
    }

    @Test
    void shouldNotCreateLabelsInApplyModeWhenCreateDisabled() {
      labeler.applyOrSuggest(request(false, List.of("bug"), List.of(label("bug"))));
      verify(labelClient, never())
          .createLabel(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void shouldCreateMissingLabelsThenAddWhenCreateEnabled() {
      when(labelsConfig.allowCreate()).thenReturn(true);
      // A null-named label in the set is filtered out while building the "already exists" view.
      labeler.applyOrSuggest(
          request(
              false,
              List.of("bug", "area/api"),
              java.util.Arrays.asList(label(null), label("bug"))));

      // Only the missing label is created; the existing one is left alone.
      var createCaptor = ArgumentCaptor.forClass(GitHubLabelClient.CreateLabelRequest.class);
      verify(labelClient)
          .createLabel(eq("token"), anyString(), eq("octo"), eq("repo"), createCaptor.capture());
      assertEquals("area/api", createCaptor.getValue().name());
      verify(labelClient)
          .addLabels(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
    }

    @Test
    void shouldPostSuggestionCommentInSuggestModeOnFirstReview() {
      when(labelsConfig.apply()).thenReturn(false);
      labeler.applyOrSuggest(request(true, List.of("bug"), List.of(label("bug"))));

      var captor = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
      verify(commentClient)
          .createComment(anyString(), anyString(), eq("octo"), eq("repo"), eq(7), captor.capture());
      assertTrue(captor.getValue().body().contains("`bug`"));
      verify(labelClient, never())
          .addLabels(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
    }

    @Test
    void shouldNotCommentInSuggestModeOnFollowUpReview() {
      when(labelsConfig.apply()).thenReturn(false);
      labeler.applyOrSuggest(request(false, List.of("bug"), List.of(label("bug"))));
      verifyNoInteractions(commentClient, labelClient);
    }

    @Test
    void shouldSwallowClientFailures() {
      when(labelClient.addLabels(
              anyString(), anyString(), anyString(), anyString(), anyInt(), any()))
          .thenThrow(new RuntimeException("boom"));
      assertDoesNotThrow(
          () -> labeler.applyOrSuggest(request(false, List.of("bug"), List.of(label("bug")))));
    }

    @Test
    void shouldNotCallAddLabelsWhenEveryCreationFails() {
      when(labelsConfig.allowCreate()).thenReturn(true);
      when(labelClient.createLabel(anyString(), anyString(), anyString(), anyString(), any()))
          .thenThrow(new RuntimeException("rate limited"));

      labeler.applyOrSuggest(request(false, List.of("area/api"), List.of()));

      // The only label could not be created, so there is nothing GitHub would accept.
      verify(labelClient, never())
          .addLabels(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
    }

    @Test
    void shouldApplyOnlyTheLabelsThatExistOrWereCreated() {
      when(labelsConfig.allowCreate()).thenReturn(true);
      when(labelClient.createLabel(anyString(), anyString(), anyString(), anyString(), any()))
          .thenThrow(new RuntimeException("boom"));

      // "bug" already exists; creating "area/api" fails — only "bug" may be applied, so the
      // failed name never reaches addLabels (which would 422 the whole request).
      labeler.applyOrSuggest(request(false, List.of("bug", "area/api"), List.of(label("bug"))));

      var captor = ArgumentCaptor.forClass(GitHubLabelClient.AddLabelsRequest.class);
      verify(labelClient)
          .addLabels(
              anyString(), anyString(), anyString(), anyString(), anyInt(), captor.capture());
      assertEquals(List.of("bug"), captor.getValue().labels());
    }

    @Test
    void shouldNotAddLabelsWhenPrIsAlreadyAtMax() {
      when(labelsConfig.maxLabels()).thenReturn(3);
      // The PR already carries max labels from earlier reviews — adding more would exceed the cap.
      when(reads.issueLabels(anyString(), anyString(), anyString(), anyInt()))
          .thenReturn(List.of(label("a"), label("b"), label("c")));

      labeler.applyOrSuggest(request(false, List.of("d"), List.of(label("d"))));

      verify(labelClient, never())
          .addLabels(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
    }

    @Test
    void shouldOnlyTopUpToMaxAgainstLabelsAlreadyOnThePr() {
      when(labelsConfig.maxLabels()).thenReturn(3);
      // Two labels already present, so only one more may be added regardless of how many match.
      when(reads.issueLabels(anyString(), anyString(), anyString(), anyInt()))
          .thenReturn(List.of(label("a"), label("b")));

      labeler.applyOrSuggest(request(false, List.of("c", "d"), List.of(label("c"), label("d"))));

      var captor = ArgumentCaptor.forClass(GitHubLabelClient.AddLabelsRequest.class);
      verify(labelClient)
          .addLabels(
              anyString(), anyString(), anyString(), anyString(), anyInt(), captor.capture());
      assertEquals(List.of("c"), captor.getValue().labels());
    }

    @Test
    void shouldSkipLabelsAlreadyOnThePrWithoutSpendingBudget() {
      when(labelsConfig.maxLabels()).thenReturn(3);
      // "bug" is already on the PR; re-adding it is a no-op, so its budget slot frees up for
      // "docs".
      when(reads.issueLabels(anyString(), anyString(), anyString(), anyInt()))
          .thenReturn(List.of(label("bug")));

      labeler.applyOrSuggest(
          request(false, List.of("bug", "docs"), List.of(label("bug"), label("docs"))));

      var captor = ArgumentCaptor.forClass(GitHubLabelClient.AddLabelsRequest.class);
      verify(labelClient)
          .addLabels(
              anyString(), anyString(), anyString(), anyString(), anyInt(), captor.capture());
      assertEquals(List.of("docs"), captor.getValue().labels());
    }

    @Test
    void shouldNotCallAddLabelsWhenEverySuggestionIsAlreadyOnThePr() {
      when(labelsConfig.maxLabels()).thenReturn(3);
      // The only matching suggestion is already on the PR, so there is nothing new to add.
      when(reads.issueLabels(anyString(), anyString(), anyString(), anyInt()))
          .thenReturn(List.of(label("bug")));

      labeler.applyOrSuggest(request(false, List.of("bug"), List.of(label("bug"))));

      verify(labelClient, never())
          .addLabels(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
    }

    @Test
    void shouldIgnoreCurrentLabelsWithNullOrBlankNames() {
      when(labelsConfig.maxLabels()).thenReturn(3);
      // Defensive: a PR label with a null/blank name must not count against the budget.
      when(reads.issueLabels(anyString(), anyString(), anyString(), anyInt()))
          .thenReturn(java.util.Arrays.asList(label(null), label(" "), label("bug")));

      labeler.applyOrSuggest(request(false, List.of("docs"), List.of(label("docs"))));

      var captor = ArgumentCaptor.forClass(GitHubLabelClient.AddLabelsRequest.class);
      verify(labelClient)
          .addLabels(
              anyString(), anyString(), anyString(), anyString(), anyInt(), captor.capture());
      assertEquals(List.of("docs"), captor.getValue().labels());
    }

    @Test
    void shouldStillApplyWhenCurrentLabelLookupFails() {
      when(reads.issueLabels(anyString(), anyString(), anyString(), anyInt()))
          .thenThrow(new RuntimeException("rate limited"));

      labeler.applyOrSuggest(request(false, List.of("bug"), List.of(label("bug"))));

      var captor = ArgumentCaptor.forClass(GitHubLabelClient.AddLabelsRequest.class);
      verify(labelClient)
          .addLabels(
              anyString(), anyString(), anyString(), anyString(), anyInt(), captor.capture());
      assertEquals(List.of("bug"), captor.getValue().labels());
    }
  }

  @Nested
  class FetchExistingLabels {

    @Test
    void shouldReturnEmptyWhenDisabled() {
      when(labelsConfig.enabled()).thenReturn(false);
      assertTrue(labeler.fetchExistingLabels("token", "octo", "repo").isEmpty());
      verifyNoInteractions(reads);
    }

    @Test
    void blockedLabelsAreNeverOfferedToTheModel() {
      when(labelsConfig.blocked()).thenReturn(Optional.of(List.of(" Review ", "", "wip")));
      when(reads.repositoryLabels("token", "octo", "repo", PrLabeler.MAX_LABEL_PAGES))
          .thenReturn(
              List.of(
                  label("bug"),
                  label("review"),
                  label("WIP"),
                  new GitHubLabelClient.Label(null, null, "ededed")));

      var names =
          labeler.fetchExistingLabels("token", "octo", "repo").stream()
              .map(GitHubLabelClient.Label::name)
              .toList();

      assertEquals(java.util.Arrays.asList("bug", null), names);
    }

    @Test
    void shouldReturnEmptyOnFailure() {
      when(reads.repositoryLabels("token", "octo", "repo", PrLabeler.MAX_LABEL_PAGES))
          .thenThrow(new RuntimeException("rate limited"));
      assertTrue(labeler.fetchExistingLabels("token", "octo", "repo").isEmpty());
    }
  }

  @Nested
  class BuildLabelGuidance {

    @Test
    void shouldReturnEmptyForNoLabels() {
      assertEquals("", PrLabeler.buildLabelGuidance(List.of(), false));
      assertEquals("", PrLabeler.buildLabelGuidance(null, false));
    }

    @Test
    void shouldReturnEmptyWhenEveryLabelNameIsBlank() {
      assertEquals(
          "", PrLabeler.buildLabelGuidance(java.util.Arrays.asList(label(null), label(" ")), true));
    }

    @Test
    void shouldRenderHeaderLabelListAndRestrictWhenCreateDisabled() {
      var rendered =
          PrLabeler.buildLabelGuidance(
              List.of(label("bug", "Something is broken"), label("docs")), false);
      assertTrue(rendered.contains("## Available Repository Labels"));
      assertTrue(rendered.contains("- bug: Something is broken\n"));
      assertTrue(rendered.contains("- docs\n"));
      assertTrue(
          rendered.contains("Choose only labels from the list above — do not invent new ones."));
    }

    @Test
    void shouldInviteNewLabelsWhenCreateEnabled() {
      var rendered = PrLabeler.buildLabelGuidance(List.of(label("bug")), true);
      assertTrue(rendered.contains("## Available Repository Labels"));
      assertTrue(rendered.contains("- bug\n"));
      assertTrue(rendered.contains("you may propose a short, lower-case, hyphenated new label"));
    }

    @Test
    void shouldSkipNullOrBlankNamesAndBlankDescriptions() {
      var rendered =
          PrLabeler.buildLabelGuidance(
              java.util.Arrays.asList(
                  label(null), label(" "), label("docs", "  "), label("bug", "broken")),
              false);
      // Null- and blank-named labels are skipped; blank description dropped, the real one kept.
      assertTrue(rendered.contains("- docs\n"));
      assertTrue(rendered.contains("- bug: broken\n"));
      assertFalse(rendered.contains("null"));
    }
  }
}
