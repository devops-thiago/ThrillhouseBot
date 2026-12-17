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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class ClosedThisRoundTest {

  private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
  private static final BotIdentity BOT = new BotIdentity(Set.of("thrillhousebot[bot]"));

  private static ReviewResponse.Finding finding(String file, int line, String title) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("high")
        .file(file)
        .line(line)
        .title(title)
        .description("d")
        .build();
  }

  private static ReviewResult.PreviousFindingStatus status(int id, String status, String note) {
    return new ReviewResult.PreviousFindingStatus(id, status, note);
  }

  private static ReviewResult.PreviousFindingStatus earlier(
      ReviewResponse.Finding finding, String status) {
    return new ReviewResult.PreviousFindingStatus(
        0, status, FollowUpAnalyzer.FIX_LANDED_NOTE, new ReviewResult.EarlierRound(finding, null));
  }

  private static ReviewResult round(ReviewResult.PreviousFindingStatus... statuses) {
    return ReviewResult.builder(List.of(), ReviewResult.Verdict.of(null))
        .previousStatuses(List.of(statuses))
        .build();
  }

  @Test
  void resolvedComeBeforeSupersededWithTheBotsOwnReasons() {
    var previous = List.of(finding("a.java", 3, "Left diff"), finding("b.java", 7, "Fixed"));
    var result =
        round(
            status(1, "superseded", FollowUpAnalyzer.SUPERSEDED_NOTE),
            status(2, "resolved", FollowUpAnalyzer.FIX_LANDED_NOTE));

    assertTrue(ClosedThisRound.any(result, previous));
    assertEquals(
        "<details>\n<summary>Closed this round: 2</summary>\n\n"
            + "Checked at "
            + SHA
            + ":\n\n"
            + "- ~~Fixed~~ (`b.java:7`) ✓ Resolved: "
            + MarkdownSafe.inline(FollowUpAnalyzer.FIX_LANDED_NOTE)
            + "\n- ~~Left diff~~ (`a.java:3`) 🗂️ Superseded: "
            + MarkdownSafe.inline(FollowUpAnalyzer.SUPERSEDED_NOTE)
            + "\n\n</details>\n\n",
        ClosedThisRound.render(result, previous, SHA, BOT));
  }

  @Test
  void aRoundThatOnlySupersededStillHasTheList() {
    var previous = List.of(finding("a.java", 3, "Left diff"));

    assertTrue(ClosedThisRound.any(round(status(1, "superseded", null)), previous));
  }

  @Test
  void aNoteTheModelWroteIsNotRepeated() {
    var previous = List.of(finding("a.java", 3, "Fixed"), finding("b.java", 4, "Also fixed"));
    var result = round(status(1, "resolved", "the model says so"), status(2, "resolved", null));

    var list = ClosedThisRound.render(result, previous, " ", BOT);

    assertTrue(list.contains("- ~~Fixed~~ (`a.java:3`) ✓ Resolved\n"), list);
    assertTrue(list.contains("- ~~Also fixed~~ (`b.java:4`) ✓ Resolved\n"), list);
    assertFalse(list.contains("Checked at"), list);
    assertFalse(list.contains("the model says so"), list);
  }

  @Test
  void everyTildeOfATitleIsEscapedOnceHoweverManyStandTogether() {
    for (var tildes : List.of("~", "~~", "~~~", "~~~~~")) {
      var previous = List.of(finding("a.java", 3, "drop " + tildes + "this\\" + tildes + " now"));

      var list = ClosedThisRound.render(round(status(1, "resolved", null)), previous, null, BOT);

      var escaped = "\\~".repeat(tildes.length());
      assertTrue(
          list.contains("- ~~drop " + escaped + "this\\\\" + escaped + " now~~ (`a.java:3`)"),
          list);
    }
    assertEquals("a\\~b", ClosedThisRound.tildesEscaped("a\\~b"));
    assertEquals("a\\\\\\~b", ClosedThisRound.tildesEscaped("a\\\\~b"));
  }

  @Test
  void aTitleCannotBreakTheStrikethroughAndABlankOneLeavesTheLocation() {
    var previous = List.of(finding("a.java", 3, "drop ~~this~~"), finding("b.java", 4, " "));
    var result = round(status(1, "resolved", null), status(2, "resolved", null));

    var list = ClosedThisRound.render(result, previous, null, BOT);

    assertTrue(list.contains("- ~~drop \\~\\~this\\~\\~~~ (`a.java:3`)"), list);
    assertTrue(list.contains("- `b.java:4` ✓ Resolved"), list);
  }

  /**
   * Every earlier round's finding the round closed is counted and named: the count is the number of
   * statuses. One of two used to be left out when the round's own status closed a finding that read
   * like it, so two findings left the open set with one counted.
   */
  @Test
  void everyEarlierRoundsFindingTheRoundClosedIsNamed() {
    var result =
        round(
            earlier(finding("old.java", 9, "Older"), "resolved"),
            earlier(finding("x.java", 1, "Older copy of a finding the round closed"), "resolved"));

    var list = ClosedThisRound.render(result, null, SHA, BOT);

    assertTrue(list.contains("Closed this round: 2</summary>"), list);
    assertTrue(list.contains("~~Older~~ (`old.java:9`)"), list);
    assertTrue(list.contains("Older copy of a finding the round closed"), list);
  }

  @Test
  void aRoundThatClosedNothingNamedHasNoList() {
    var previous = List.of(finding("a.java", 3, "Open"));
    var result =
        round(
            status(1, "unresolved", null),
            status(0, "resolved", null),
            status(5, "resolved", null),
            earlier(finding("b.java", 1, "Held"), "unresolved"));

    assertFalse(ClosedThisRound.any(result, previous));
    assertEquals("", ClosedThisRound.render(result, previous, SHA, BOT));
  }

  @Test
  void aLongListIsCutAtTen() {
    var previous =
        IntStream.rangeClosed(1, 12).mapToObj(i -> finding("f.java", i, "t" + i)).toList();
    var result =
        round(
            IntStream.rangeClosed(1, 12)
                .mapToObj(i -> status(i, "resolved", null))
                .toArray(ReviewResult.PreviousFindingStatus[]::new));

    var list = ClosedThisRound.render(result, previous, SHA, BOT);

    assertTrue(list.contains("Closed this round: 12</summary>"), list);
    assertTrue(list.contains("~~t10~~"), list);
    assertFalse(list.contains("~~t11~~"), list);
    assertTrue(list.contains("- …and 2 more\n"), list);
  }

  @Test
  void theListNamesWhatTheReviewBodyNamesPastTheCap() {
    var previous =
        IntStream.rangeClosed(1, 22).mapToObj(i -> finding("f.java", i, "t" + i)).toList();
    var result =
        round(
            IntStream.rangeClosed(1, 22)
                .mapToObj(i -> status(i, i <= 11 ? "resolved" : "superseded", null))
                .toArray(ReviewResult.PreviousFindingStatus[]::new));

    var list = ClosedThisRound.render(result, previous, SHA, BOT);
    var body = ClosedFindingNames.reviewBodySection(result, previous, BOT);

    assertTrue(list.contains("Closed this round: 22</summary>"), list);
    assertTrue(body.contains("closed 22 previous finding(s)"), body);
    for (var line = 1; line <= 22; line++) {
      var locator = "`f.java:" + line + "`";
      assertEquals(body.contains(locator), list.contains(locator), locator);
    }
  }

  @Test
  void aTitleEndingInABackslashStaysStruckThrough() {
    var previous = List.of(finding("a.java", 3, "Regex ends with \\"));

    var list = ClosedThisRound.render(round(status(1, "resolved", null)), previous, null, BOT);

    assertTrue(list.contains("~~Regex ends with \\\\~~ (`a.java:3`)"), list);
  }

  @Test
  void theSummaryMarksThePlaceOnlyWhenTheRoundClosedSomething() {
    var previous = List.of(finding("a.java", 3, "Fixed"));
    var generator = new PrSummaryGenerator(false);
    var sources = PrSummaryGenerator.DescriptionSources.NONE.withRound(previous, "");

    var closed =
        generator.generate(
            1,
            1,
            0,
            List.of(),
            new CiFailureOverview.Overview(null, ""),
            round(status(1, "resolved", null)),
            sources);
    var open =
        generator.generate(
            1,
            1,
            0,
            List.of(),
            new CiFailureOverview.Overview(null, ""),
            round(status(1, "unresolved", null)),
            sources);

    assertTrue(closed.contains(ClosedThisRound.ANCHOR), closed);
    assertFalse(open.contains(ClosedThisRound.ANCHOR), open);
  }

  /** The summary comment posted for {@code summary} under the closed-list {@code setting}. */
  private static String postedSummary(String setting, String summary) {
    var commentClient = mock(GitHubCommentClient.class);
    var config = mock(ThrillhouseConfig.class);
    var reviewConfig = mock(ThrillhouseConfig.ReviewConfig.class);
    when(config.review()).thenReturn(reviewConfig);
    if (!"unset".equals(setting)) {
      var closedList = mock(ThrillhouseConfig.SummaryClosedListConfig.class);
      when(closedList.enabled()).thenReturn("on".equals(setting));
      when(reviewConfig.summaryClosedList()).thenReturn(closedList);
    }
    var publisher =
        new ReviewPublisher(
            mock(GitHubReviewClient.class),
            commentClient,
            mock(ReviewThreadService.class),
            mock(SuggestionFormatter.class),
            mock(FollowUpAnalyzer.class),
            mock(PrLabeler.class),
            config,
            BOT,
            new PendingReviewGuard(),
            new StrandedThreads(mock(GitHubReviewClient.class), BOT, new WithdrawalTiming()));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(null))
            .summaryMarkdown(summary)
            .previousStatuses(List.of(status(1, "resolved", null)))
            .build();

    publisher.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth",
            "o",
            "r",
            1,
            result,
            true,
            null,
            null,
            SHA,
            List.of(finding("a.java", 3, "Fixed")),
            InlineComments.NONE));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), any(), eq("o"), eq("r"), eq(1), body.capture());
    return body.getValue().body();
  }

  @ParameterizedTest
  @ValueSource(strings = {"on", "off", "unset"})
  void thePublisherPutsTheListInItsPlaceOrTakesThePlaceOut(String setting) {
    var enabled = "on".equals(setting);

    var posted = postedSummary(setting, "before\n\n" + ClosedThisRound.ANCHOR + "after");

    assertFalse(posted.contains(ClosedThisRound.ANCHOR.strip()), posted);
    assertEquals(enabled, posted.contains("~~Fixed~~ (`a.java:3`)"), posted);
    assertEquals(enabled, posted.contains("Checked at " + SHA), posted);
    assertTrue(posted.contains("before\n\n"), posted);
    assertTrue(posted.endsWith("after"), posted);
  }

  /**
   * The place is the line the summary wrote, outside any fenced block. A block of quoted code can
   * hold the same line, before the place or after it: it is code, and stays as it was posted. Every
   * such line used to be replaced, so the list, or nothing, stood inside the quoted code.
   */
  @ParameterizedTest
  @ValueSource(strings = {"on", "off"})
  void theListTakesThePlaceTheSummaryMarkedAndNoLineOfQuotedCode(String setting) {
    var quoted = "```html\n" + ClosedThisRound.ANCHOR + "<p>template</p>\n```";
    var summary =
        "before\n\n" + quoted + "\n\n" + ClosedThisRound.ANCHOR + "after\n\n" + quoted + "\n";

    var posted = postedSummary(setting, summary);

    assertEquals(2, posted.split(Pattern.quote(quoted), -1).length - 1, posted);
    var between = posted.substring(posted.indexOf(quoted) + quoted.length());
    between = between.substring(0, between.indexOf(quoted));
    assertFalse(between.contains(ClosedThisRound.ANCHOR.strip()), posted);
    assertEquals("on".equals(setting), between.contains("~~Fixed~~ (`a.java:3`)"), posted);
    assertEquals("on".equals(setting) ? 1 : 0, posted.split("~~Fixed~~", -1).length - 1, posted);
  }

  /** A summary whose only such line is quoted code has no place: nothing is put in or taken out. */
  @Test
  void aSummaryThatOnlyQuotesTheLineIsLeftAsItIs() {
    var summary = "before\n\n```\n" + ClosedThisRound.ANCHOR + "code\n```\n\nafter";

    var posted = postedSummary("on", summary);

    assertTrue(posted.contains(summary), posted);
    assertFalse(posted.contains("~~Fixed~~"), posted);
  }
}
