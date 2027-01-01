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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.PromptVocabulary;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/**
 * #1959: what an earlier round stored of a finding on a file whose content is now withheld. A round
 * stored before the file was on the list can quote its lines, so a prompt is given the finding's
 * place and, for one a fixed rule or the scan raised, the rule's title, and nothing else.
 */
class WithheldStoredFindingsTest {

  private static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));
  private static final Predicate<String> ENV = ".env"::equals;
  private static final String QUOTED = "API_TOKEN=first-value";

  private final FollowUpAnalyzer analyzer = new FollowUpAnalyzer(TestMappers.strict());

  private static ReviewResponse.Finding modelFinding(String file) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("high")
        .file(file)
        .line(3)
        .title("Token " + QUOTED + " is committed")
        .description("The line `" + QUOTED + "` writes out a token.")
        .suggestionOld(QUOTED)
        .suggestionNew("API_TOKEN=${API_TOKEN}")
        .build();
  }

  private static ReviewResponse.Finding scanFinding() {
    return ReviewResponse.Finding.builder()
        .risk("critical")
        .confidence("high")
        .file(".env")
        .line(4)
        .title("Security scan: hardcoded GitHub token (ghp_…, 40 chars)")
        .description("It is shown as (ghp_…, 40 chars).\n\n" + SecurityScan.PROVENANCE)
        .build();
  }

  private static GitHubReviewClient.PullRequestComment comment(
      long id, Long inReplyTo, String login, String body) {
    return GitHubReviewClient.PullRequestComment.builder(id)
        .inReplyToId(inReplyTo)
        .path(".env")
        .line(3)
        .body(body)
        .user(new GitHubReviewClient.ReviewResponse.User(login))
        .authorAssociation("OWNER")
        .build();
  }

  private String context(
      List<ReviewResponse.Finding> previous,
      List<GitHubReviewClient.PullRequestComment> comments,
      List<ReviewResponse.Finding> openEarlier) {
    return analyzer.buildPreviousFindingsContext(
        previous,
        true,
        List.of(),
        new FollowUpAnalyzer.ReplyThreads(comments, BOT, KnownWriters.ALL, ENV),
        List.of(),
        Set.of(),
        openEarlier);
  }

  @Test
  void aNumberedFindingOnAWithheldFileIsListedByItsPlaceAndItsKey() {
    var onEnv = modelFinding(".env");
    var onSource = modelFinding("src/App.java");

    var listed = context(List.of(onEnv, scanFinding(), onSource), List.of(), List.of());

    assertEquals(
        1, count(listed, QUOTED + "` writes out"), "only the other file's text: " + listed);
    assertTrue(
        listed.contains(
            "1. (key "
                + SuggestionFormatter.findingKey(".env", 3, onEnv.title())
                + ") [HIGH] .env:3 — "
                + WithheldFiles.UNNAMED_FINDING
                + "\n"),
        listed);
    assertTrue(
        listed.contains("[CRITICAL] .env:4 — Security scan: hardcoded GitHub token\n"), listed);
    assertFalse(listed.contains("ghp_…"), listed);
    assertTrue(listed.contains("src/App.java:3 — Token " + QUOTED + " is committed"), listed);
  }

  @Test
  void theUnnumberedListsOfEarlierRoundsHoldNoTitleOfSuchAFindingEither() {
    var listed = context(List.of(), List.of(), List.of(modelFinding(".env"), scanFinding()));

    assertFalse(listed.contains(QUOTED), listed);
    assertFalse(listed.contains("ghp_…"), listed);
    assertTrue(listed.contains("- .env:3 — " + WithheldFiles.UNNAMED_FINDING), listed);
    assertTrue(listed.contains("- .env:4 — Security scan: hardcoded GitHub token\n"), listed);
  }

  @Test
  void theBotsOwnRepliesOnSuchAThreadAreLeftOutAndAMaintainersKept() {
    var finding = modelFinding(".env");
    var root =
        comment(
            10,
            null,
            "thrillhousebot[bot]",
            "**HIGH — "
                + finding.title()
                + "**\n\n"
                + finding.description()
                + "\n<!-- thrillhousebot:finding=1 key="
                + SuggestionFormatter.findingKey(".env", 3, finding.title())
                + " -->");
    var botReply = comment(11, 10L, "thrillhousebot[bot]", "The hunk shows `" + QUOTED + "`.");
    var maintainerReply = comment(12, 10L, "alice", "This one is a test value.");
    var gone =
        GitHubReviewClient.PullRequestComment.builder(13)
            .inReplyToId(10L)
            .path(".env")
            .body("From an account that is gone.")
            .build();

    var listed =
        context(List.of(finding), List.of(root, botReply, maintainerReply, gone), List.of());

    assertFalse(listed.contains(QUOTED), listed);
    assertTrue(listed.contains("@unknown"), listed);
    assertTrue(listed.contains("@alice: This one is a test value."), listed);
  }

  @Test
  void theOlderRoundsFindingsNumberedForAStatusAreReducedTheSameWay() {
    var listing = new PriorListing(List.of(modelFinding(".env"), scanFinding()), List.of(1, 1), 0);

    var listed = FollowUpAnalyzer.formatEarlierListed(listing, ENV);

    assertFalse(listed.contains(QUOTED), listed);
    assertFalse(listed.contains("ghp_…"), listed);
    assertTrue(listed.contains(".env:3 — " + WithheldFiles.UNNAMED_FINDING), listed);
  }

  @Test
  void aFindingOnAnyOtherFileOrWithNoFileIsLeftAsItIs() {
    var onSource = modelFinding("src/App.java");
    var noFile = modelFinding(null);

    assertSame(onSource, WithheldFiles.forPrompt(onSource, ENV));
    assertSame(noFile, WithheldFiles.forPrompt(noFile, ENV));
  }

  @Test
  void aTitleIsKeptOnlyAsTheRuleWroteItWithNoPartOfAValue() {
    assertEquals(
        "Security scan: hardcoded credential",
        WithheldFiles.titleForPrompt(
            "Security scan: hardcoded credential in DB_PASS (q8…, 9 chars)"));
    assertEquals(
        "Security scan: key file added",
        WithheldFiles.titleForPrompt("Security scan: key file added"));
    assertEquals(WithheldFiles.UNNAMED_FINDING, WithheldFiles.titleForPrompt("Hardcoded token"));
    assertEquals(WithheldFiles.UNNAMED_FINDING, WithheldFiles.titleForPrompt(null));
    // It is prompt text, held to the wording a pull request's author would read.
    assertEquals(List.of(), PromptVocabulary.violations("it", WithheldFiles.UNNAMED_FINDING));
  }

  @Test
  void aCommentOfTheBotsOnSuchAFileIsReducedToWhatAFixedRuleWrote() {
    var model = "**HIGH — Token committed**\n\nThe line `" + QUOTED + "` writes out a token.";
    var scan =
        "**CRITICAL — Security scan: hardcoded GitHub token (ghp_…, 40 chars)**\n\nShown as"
            + " (ghp_…, 40 chars).\n\n"
            + SecurityScan.PROVENANCE;

    assertEquals(WithheldFiles.UNNAMED_FINDING, WithheldFiles.commentForPrompt(model));
    assertEquals("Security scan: hardcoded GitHub token", WithheldFiles.commentForPrompt(scan));
    assertEquals(WithheldFiles.UNNAMED_FINDING, WithheldFiles.commentForPrompt(null));
    assertEquals(
        "Security scan: key file added",
        WithheldFiles.commentForPrompt("**HIGH — Security scan: key file added**"));
  }

  private static int count(String text, String part) {
    return text.split(java.util.regex.Pattern.quote(part), -1).length - 1;
  }
}
