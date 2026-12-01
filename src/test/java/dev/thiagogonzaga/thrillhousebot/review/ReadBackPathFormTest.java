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
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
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
    var naming =
        FollowUpAnalyzer.CommentNaming.of(
            read("@thrillhousebot resolved " + PATH + ":5 — " + TITLE));

    assertTrue(naming.names(PATH, 5, TITLE));
    assertTrue(naming.namesPathAndLine(PATH, 5, TITLE));
    assertFalse(naming.names(PATH, 50, TITLE));
    assertFalse(naming.namesPathAndLine("src/Other.java", 5, TITLE));
  }

  /** The clear directive on the conversation drops the cleared finding raised again. */
  @Test
  void aConversationClearDirectiveCoversTheFindingRaisedAgain() {
    var prior =
        new ReviewResponse.Finding(
            "medium", "high", PATH, 5, TITLE, "Entries are kept after a write.", null, null);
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
            new ReviewResponse(List.of(prior), List.of(), null),
            List.of(
                new ReviewResponse(List.of(), List.of(), null),
                new ReviewResponse(List.of(prior), List.of(), null)),
            List.of(Instant.parse("2026-01-03T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z")),
            cleared,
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
  }

  /**
   * What this checks, and no more: a {@code path:line} is looked for in a comment's text only by
   * two private methods of {@code FollowUpAnalyzer}, so only that source can hand them a locator,
   * and every path and line it joins, other than for a log line, is joined by the read-back helper.
   * A comparison of another kind, in another source, is not seen here; its case belongs in this
   * class.
   */
  @Test
  void followUpAnalyzerJoinsEveryLocatorItLooksForThroughTheReadBackHelper() throws IOException {
    var source =
        Files.readString(
            Path.of("src/main/java/dev/thiagogonzaga/thrillhousebot/review/FollowUpAnalyzer.java"));
    for (var lookup : List.of("namesLocator(", "namesWholeLocator(")) {
      assertTrue(source.contains("private static boolean " + lookup), lookup);
    }
    var joined = Pattern.compile("\\+ \":\" \\+");

    assertEquals(
        List.of("return ReadBack.of(path + \":\" + line);"),
        source
            .lines()
            .filter(line -> joined.matcher(line).find())
            .filter(line -> !line.contains("LogSafe.oneLine("))
            .map(String::strip)
            .toList());
  }
}
