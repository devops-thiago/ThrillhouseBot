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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * A text read back from GitHub comes in with its runs of combining marks cut, and a finding's path
 * is held as written. Wherever a path is looked for in such a text, it is looked for in the form
 * the text has ({@link ReadBack#of}), so a path that holds a longer run than the cut keeps is found
 * like any other. Each reader of a comment that names a path has its case here; the lookup of the
 * findings a previous summary named has its own beside the other cases of that section ({@code
 * DescriptionSectionScreenTest#aFindingThePreviousRoundNamedOnAPathCutWhenReadStaysNamed}).
 */
class ReadBackPathFormTest {

  private static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));

  /** A path whose run of combining marks is longer than a text read back keeps. */
  private static final String PATH =
      "src/Cafe" + "\u0301".repeat(CombiningMarks.MAX_RUN + 10) + ".java";

  private static final String TITLE = "The cache is never invalidated";

  private static final GitHubReviewClient.ReviewResponse.User MAINTAINER =
      new GitHubReviewClient.ReviewResponse.User("maintainer");

  /** {@code written} as a comment read from GitHub holds it. */
  private static String read(String written) {
    return IssueComments.of(1L, written, MAINTAINER).body();
  }

  @Test
  void thePathIsLongerThanWhatAReadKeeps() {
    assertNotEquals(PATH, read(PATH), "the path must be cut on read, or this suite tests nothing");
    assertEquals(read(PATH + ":5"), ReadBack.of(PATH + ":5"));
    assertEquals("src/A.java:5", ReadBack.of("src/A.java:5"));
  }

  @Test
  void aThreadDirectiveNamingThePathAndLineAppliesToItsFinding() {
    var body = read("@thrillhousebot resolved " + PATH + ":5");

    assertTrue(FollowUpAnalyzer.threadDirectiveNamesItsFinding(body, PATH, List.of(5)));
    assertFalse(FollowUpAnalyzer.threadDirectiveNamesItsFinding(body, PATH, List.of(6)));
    assertFalse(
        FollowUpAnalyzer.threadDirectiveNamesItsFinding(body, "src/Other.java", List.of(5)));
  }

  @Test
  void aConversationCommentNamingThePathLineAndTitleNamesTheFinding() {
    var resolved =
        FollowUpAnalyzer.ConversationDirectives.of(
            read("@thrillhousebot resolved " + PATH + ":5 — " + TITLE), BOT);

    assertTrue(resolved.clears(PATH, 5, TITLE));
    assertTrue(resolved.namesPathAndLine(FollowUpAnalyzer.Locator.of(PATH, 5), TITLE));
    assertFalse(resolved.clears(PATH, 50, TITLE));
    assertFalse(resolved.namesPathAndLine(FollowUpAnalyzer.Locator.of("src/Other.java", 5), TITLE));

    var declined =
        FollowUpAnalyzer.ConversationDirectives.of(
            read("@thrillhousebot declined " + PATH + ":5 — " + TITLE + "\nBy design."), BOT);
    assertTrue(declined.declines(PATH, 5, TITLE));
    assertFalse(declined.declines(PATH, 50, TITLE));
  }

  /** The clear directive on the conversation drops the cleared finding raised again. */
  @Test
  void aConversationClearDirectiveCoversTheFindingRaisedAgain() {
    var prior =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file(PATH)
            .line(5)
            .title(TITLE)
            .description("Entries are kept after a write.")
            .build();
    var cleared =
        List.of(
            IssueComments.of(
                901L,
                "@thrillhousebot resolved `" + PATH + ":5` — " + TITLE,
                MAINTAINER,
                "MEMBER",
                "2026-01-02T00:00:00Z"));

    var kept =
        FollowUpAnalyzer.withoutConversationCleared(
            ReviewResponse.builder().findings(List.of(prior)).build(),
            List.of(
                ReviewResponse.builder().build(),
                ReviewResponse.builder().findings(List.of(prior)).build()),
            Conversations.of(
                cleared,
                List.of(
                    Instant.parse("2026-01-03T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z"))),
            new DiffLineResolver(
                Map.of(),
                List.of(),
                DiffLineResolver.HeadFiles.NONE,
                (round, path) ->
                    round == 1
                        ? DiffLineResolver.FileChange.UNCHANGED
                        : DiffLineResolver.FileChange.CHANGED),
            BOT,
            KnownWriters.ALL);

    assertEquals(List.of(), kept.findings());
  }

  /** The key a listed bullet is found by is in the form a review body read back has. */
  @Test
  void theKeyOfAListedBulletIsFoundInTheBodyReadBack() {
    var finding = new Finding(RiskLevel.HIGH, Confidence.HIGH, PATH, 3, TITLE, "why", null, null);
    var posted = "- **HIGH:** " + TITLE + " (" + MarkdownSafe.codeSpan(PATH + ":3") + ")\n  why";

    assertTrue(
        ReviewPublisher.listingKeys(finding).stream().anyMatch(read(posted)::contains),
        ReviewPublisher.listingKeys(finding).toString());

    var nested = read(NestedFindingDetails.renderFinding(finding, ""));
    assertTrue(ReviewPublisher.listingKeys(finding).stream().anyMatch(nested::contains), nested);
  }

  /**
   * The two lookups of a {@code path:line} in a comment's text, and the test of a finding's naming
   * built on them, take a {@code FollowUpAnalyzer.Locator} and no string that could be one. A
   * locator can be made in one way, from a path and a line, in the form a text read back has. So no
   * caller, in this source or another, can look for a path it joined itself.
   */
  @Test
  void aLocatorLookedForInACommentCanOnlyBeBuiltFromAPathAndALine() {
    var lookups =
        Arrays.stream(FollowUpAnalyzer.class.getDeclaredMethods())
            .filter(method -> LOOKUPS.contains(method.getName()))
            .toList();
    assertEquals(
        LOOKUPS, lookups.stream().map(Method::getName).collect(Collectors.toSet()), "all three");
    for (var lookup : lookups) {
      assertTrue(Modifier.isPrivate(lookup.getModifiers()), lookup.toString());
      assertEquals(
          FollowUpAnalyzer.Locator.class, lookup.getParameterTypes()[1], lookup.toString());
    }

    var constructors = FollowUpAnalyzer.Locator.class.getDeclaredConstructors();
    assertEquals(1, constructors.length);
    assertTrue(Modifier.isPrivate(constructors[0].getModifiers()));
    var factories =
        Arrays.stream(FollowUpAnalyzer.Locator.class.getDeclaredMethods())
            .filter(method -> Modifier.isStatic(method.getModifiers()) && !method.isSynthetic())
            .toList();
    assertEquals(1, factories.size(), factories.toString());
    assertEquals(
        List.of(String.class, int.class), List.of(factories.getFirst().getParameterTypes()));
    assertEquals(ReadBack.of(PATH + ":5"), FollowUpAnalyzer.Locator.of(PATH, 5).asRead());
    assertEquals("src/A.java:5", FollowUpAnalyzer.Locator.of("src/A.java", 5).asRead());
  }

  private static final Set<String> LOOKUPS =
      Set.of("namesLocator", "namesWholeLocator", "namesFinding");
}
