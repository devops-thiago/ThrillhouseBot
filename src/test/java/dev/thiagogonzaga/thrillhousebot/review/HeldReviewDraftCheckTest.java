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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.webhook.ReviewTriggerFilter;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class HeldReviewDraftCheckTest {

  private static final String ACCEPT = "application/vnd.github+json";
  private static final ReviewTriggerFilter.Skip DRAFT =
      new ReviewTriggerFilter.Skip(ReviewSkipReason.DRAFT, "PR is a draft");

  private final ReviewTriggerFilter triggerFilter = mock(ReviewTriggerFilter.class);
  private final GitHubAuthClient authClient = mock(GitHubAuthClient.class);
  private final GitHubPullRequestClient prClient = mock(GitHubPullRequestClient.class);
  private final HeldReviewDraftCheck check =
      new HeldReviewDraftCheck(triggerFilter, authClient, prClient);
  private final ReviewOrchestrator.ReviewRequest req =
      ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 7)
          .commitSha("sha")
          .prTitle("title")
          .prDescription("")
          .baseSha("base")
          .defaultBranch("main")
          .installationId(3L)
          .repositoryId(TestScopes.REPOSITORY_ID)
          .build();

  private void draftsAreSkipped() {
    when(triggerFilter.skipsDrafts()).thenReturn(true);
    when(triggerFilter.draftSkipReason(true)).thenReturn(Optional.of(DRAFT));
    when(triggerFilter.draftSkipReason(false)).thenReturn(Optional.empty());
    when(authClient.getAuthHeader(3L, "repo")).thenReturn("Bearer t");
  }

  private void pullRequestIs(boolean draft) {
    when(prClient.getPullRequest("Bearer t", ACCEPT, "owner", "repo", 7))
        .thenReturn(
            GitHubPullRequestClient.PullRequestDetails.builder()
                .title("title")
                .body("")
                .state("open")
                .draft(draft)
                .build());
  }

  @Test
  void aPullRequestThatBecameADraftIsSkippedWhenDraftsAreSkipped() {
    draftsAreSkipped();
    pullRequestIs(true);

    assertEquals(Optional.of(DRAFT), check.skipFor(req));
  }

  @Test
  void aPullRequestThatIsNotADraftIsNotSkipped() {
    draftsAreSkipped();
    pullRequestIs(false);

    assertEquals(Optional.empty(), check.skipFor(req));
  }

  @Test
  void nothingIsReadWhenDraftsAreReviewed() {
    assertEquals(Optional.empty(), check.skipFor(req));

    // The answer does not depend on GitHub.
    verifyNoInteractions(authClient, prClient);
  }

  @Test
  void theDraftIsReadWithOneCredentialAndOneReadOfThePullRequest() {
    draftsAreSkipped();
    pullRequestIs(true);

    check.skipFor(req);

    verify(authClient, times(1)).getAuthHeader(3L, "repo");
    verify(prClient, times(1)).getPullRequest("Bearer t", ACCEPT, "owner", "repo", 7);
    verifyNoMoreInteractions(authClient, prClient);
  }

  @Test
  void aPullRequestGitHubReturnsNothingForIsNotSkipped() {
    draftsAreSkipped();

    assertEquals(Optional.empty(), check.skipFor(req));
  }

  @Test
  void aReadThatFailsDoesNotSkipTheReview() {
    draftsAreSkipped();
    when(prClient.getPullRequest("Bearer t", ACCEPT, "owner", "repo", 7))
        .thenThrow(new IllegalStateException("GitHub unavailable"));

    assertEquals(Optional.empty(), check.skipFor(req));
  }

  @Test
  void aTokenThatCannotBeMintedDoesNotSkipTheReview() {
    draftsAreSkipped();
    when(authClient.getAuthHeader(3L, "repo")).thenThrow(new IllegalStateException("no token"));

    assertEquals(Optional.empty(), check.skipFor(req));
  }
}
