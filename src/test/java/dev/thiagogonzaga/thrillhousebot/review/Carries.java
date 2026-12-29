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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;

/**
 * Description-gap carries for tests, on a round where every issue the pull request links was read
 * unless a test gives the linked issues itself.
 */
final class Carries {

  /** No gap carried, and no linked issue. */
  static final DescriptionGapCarryover.Carry NONE = carry(List.of(), "");

  private Carries() {}

  /** {@code section} where every issue the pull request links was read. */
  static TicketContextResolver.LinkedIssues allRead(String section) {
    return new TicketContextResolver.LinkedIssues(
        section,
        new IssueTrackerProvider.LinkedSet(TicketContextResolver.linkedKeys(section), true));
  }

  /** A carry with no PR text to screen against, on a head that moved. */
  static DescriptionGapCarryover.Carry carry(List<String> gaps, String linkedIssues) {
    return carry(gaps, linkedIssues, null, false);
  }

  /** A carry whose listing round's PR text is not known. */
  static DescriptionGapCarryover.Carry carry(
      List<String> gaps, String linkedIssues, String prText, boolean headUnchanged) {
    return new DescriptionGapCarryover.Carry(
        gaps, allRead(linkedIssues), prText, headUnchanged, null);
  }

  /** The carry for a round with no PR text screen, on a head that moved. */
  static DescriptionGapCarryover.Carry of(
      List<GitHubCommentClient.IssueComment> conversation,
      BotIdentity botIdentity,
      String linkedIssues) {
    return of(conversation, botIdentity, linkedIssues, null, false);
  }

  /** The carry for a round with no earlier round stored. */
  static DescriptionGapCarryover.Carry of(
      List<GitHubCommentClient.IssueComment> conversation,
      BotIdentity botIdentity,
      String linkedIssues,
      String prText,
      boolean headUnchanged) {
    return of(conversation, botIdentity, linkedIssues, prText, headUnchanged, List.of());
  }

  /** The carry for a round. */
  static DescriptionGapCarryover.Carry of(
      List<GitHubCommentClient.IssueComment> conversation,
      BotIdentity botIdentity,
      String linkedIssues,
      String prText,
      boolean headUnchanged,
      List<ReviewResponse> earlierRounds) {
    return DescriptionGapCarryover.of(
        conversation, botIdentity, allRead(linkedIssues), prText, headUnchanged, earlierRounds);
  }
}
