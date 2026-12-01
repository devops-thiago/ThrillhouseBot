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

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The summary's sentence on each failing CI check, as a round posts it: built by the real {@link
 * VerdictBuilder} and {@link PrSummaryGenerator} from a CI-failure section, and read in the "What
 * this PR does" paragraph and in the ribbon's excerpt. A check's name, a failing test's name and a
 * file's path are names the pull request chooses, so each is posted as a name ({@link
 * PostedNames#assertInert}); a finding's title is prose and is escaped once.
 */
class OverviewCiNamesTest {

  private static final String PURPOSE_HEADING = "### What this PR does\n";

  private static final String PURPOSE = "Adds order totals.";

  /** A purpose that holds only the summary call's own verdict on CI, which the summary removes. */
  private static final String CI_VERDICT_ONLY =
      "CI on this commit fails the check 'test', which no finding among those verified explains.";

  private static final CiStatusEvaluator.CiEvaluation CI_CLEAR =
      new CiStatusEvaluator.CiEvaluation(List.of(), false);

  private static final DiffBudgetPlanner.BudgetPlan PLAN =
      new DiffBudgetPlanner.BudgetPlan(
          List.of(), List.of(), List.of(), true, null, null, null, null);

  private final VerdictBuilder builder =
      new VerdictBuilder(
          new PrSummaryGenerator(false),
          new FollowUpAnalyzer(new ObjectMapper()),
          FollowUpRounds.BOT,
          BlockingStrictness.BALANCED);

  static Stream<String> names() {
    return PostedNames.HOSTILE.stream();
  }

  @ParameterizedTest
  @MethodSource("names")
  void aCheckNameIsPostedAsANameInThePurposeParagraph(String name) {
    var summary = summary(PURPOSE, check(name), List.of());

    var paragraph = purposeParagraph(summary);
    assertTrue(paragraph.startsWith(PURPOSE + " " + CiFailureCitations.SENTENCE_OPENING), summary);
    PostedNames.assertInert(paragraph);
    PostedNames.assertInert(
        purposeParagraph(PromptLabelScrubber.scrubMarkdown(summary, List.of())));
  }

  /** Whatever a job log's line names as a failing test, the paragraph holds it as a name. */
  @ParameterizedTest
  @MethodSource("names")
  void aFailingTestNameIsPostedAsANameInThePurposeParagraph(String name) {
    var summary = summary(PURPOSE, check("test") + failingTests(name), List.of());

    var paragraph = purposeParagraph(summary);
    assertTrue(paragraph.startsWith(PURPOSE + " " + CiFailureCitations.SENTENCE_OPENING), summary);
    PostedNames.assertInert(paragraph);
    PostedNames.assertInert(
        purposeParagraph(PromptLabelScrubber.scrubMarkdown(summary, List.of())));
  }

  /** The job log's line is where the name above comes from: the sentence does name the test. */
  @Test
  void aFailingTestOfTheJobLogIsNamedInTheSentence() {
    var summary =
        summary(PURPOSE, check("test") + failingTests(PostedNames.HOSTILE.getFirst()), List.of());

    var paragraph = purposeParagraph(summary);
    assertTrue(paragraph.contains("`test` (failing test `"), paragraph);
    assertTrue(paragraph.endsWith("`)."), paragraph);
  }

  /**
   * The ribbon shows the first sentence of what the summary call wrote of the change. A purpose
   * that held only the call's verdict on CI leaves nothing of its own, so the ribbon shows no
   * excerpt, and the computed sentences are read under the heading alone.
   */
  @ParameterizedTest
  @MethodSource("names")
  void theRibbonShowsNoExcerptWhenThePurposeHeldOnlyACiVerdict(String name) {
    var summary = summary(CI_VERDICT_ONLY, check(name) + check("lint"), List.of());

    assertEquals(List.of(), ribbonExcerpts(summary), summary);
    var paragraph = purposeParagraph(summary);
    assertTrue(paragraph.startsWith(CiFailureCitations.SENTENCE_OPENING), summary);
    assertTrue(paragraph.endsWith(CiFailureCitations.SENTENCE_OPENING + "`lint`."), summary);
    PostedNames.assertInert(paragraph);
  }

  /** The excerpt is the call's own first sentence, never one the summary computed. */
  @Test
  void theRibbonExcerptIsTheFirstSentenceOfWhatTheCallWrote() {
    var summary =
        summary(
            "Adds order totals. Also renames the cart module.",
            check(PostedNames.HOSTILE.getFirst()),
            List.of());

    assertEquals(List.of("> Adds order totals."), ribbonExcerpts(summary), summary);
  }

  @Test
  void aPlainNameReadsAsACodeSpanAndTheFindingByItsTitle() {
    var cited =
        FollowUpRounds.finding(
            "high",
            "high",
            "src/Main.java",
            20,
            "Integer overflow on order total",
            "Multiplying two ints wraps, and the test 'order total survives a large cart' fails on"
                + " this commit.");

    var summary =
        summary(
            PURPOSE,
            check("test") + failingTests("order total survives a large cart"),
            List.of(cited));

    assertEquals(
        PURPOSE
            + " CI on this commit fails the check `test` (failing test `order total survives a large"
            + " cart`), which the finding \"Integer overflow on order total\" explains.",
        purposeParagraph(summary));
  }

  /** A title is prose the model wrote: it stays readable and is escaped once, not twice. */
  @Test
  void aFindingTitleInTheSentenceIsEscapedOnce() {
    var cited =
        FollowUpRounds.finding(
            "high",
            "high",
            "src/Main.java",
            20,
            "Overflow in `total<int>` | seen by @octocat",
            "The check \"test\" fails on this commit because the total wraps.");

    var paragraph = purposeParagraph(summary(PURPOSE, check("test"), List.of(cited)));

    assertEquals(
        PURPOSE
            + " CI on this commit fails the check `test`, which the finding \"Overflow in"
            + " &#96;total&lt;int>&#96; \\| seen by @&#8203;octocat\" explains.",
        paragraph);
  }

  /** A finding without a title is named by where it is, and a path is a name too. */
  @ParameterizedTest
  @MethodSource("names")
  void anUntitledFindingIsNamedByItsPlaceAsAName(String path) {
    var cited =
        FollowUpRounds.finding(
            "high",
            "high",
            path,
            20,
            null,
            "The check \"test\" fails on this commit because the total wraps.");

    var paragraph = purposeParagraph(summary(PURPOSE, check("test"), List.of(cited)));

    assertTrue(paragraph.contains(", which the finding at "), paragraph);
    PostedNames.assertInert(paragraph);
  }

  private String summary(String purpose, String section, List<ReviewResponse.Finding> raised) {
    var response =
        new ReviewResponse(
            raised,
            List.of(),
            new ReviewResponse.Summary(
                0,
                0,
                0,
                0,
                0,
                "Looks fine.",
                purpose,
                List.of(),
                List.of(),
                List.of(),
                null,
                List.of()));
    var ctx = new FollowUpRounds(BlockingStrictness.BALANCED).context(raised);
    return builder
        .build(ctx, response, CI_CLEAR, PLAN, "", CiFailureCitations.parse(section))
        .summaryMarkdown();
  }

  private static String check(String name) {
    return "### " + name + " (conclusion: failure)\n";
  }

  private static String failingTests(String name) {
    return "Failing tests named in the job log:\n- ✖ " + name + "\n";
  }

  /** The one line under the purpose heading. */
  private static String purposeParagraph(String summary) {
    var start = summary.indexOf(PURPOSE_HEADING);
    assertTrue(start >= 0, summary);
    var from = start + PURPOSE_HEADING.length();
    var paragraph = summary.substring(from, summary.indexOf('\n', from));
    assertEquals(
        "", summary.substring(from + paragraph.length(), from + paragraph.length() + 2).strip());
    return paragraph;
  }

  /**
   * The quoted lines of the ribbon after its verdict card, which hold one at most: the excerpt. The
   * card is the ribbon's first quote, an alert that ends at the blank line under it.
   */
  private static List<String> ribbonExcerpts(String summary) {
    var end = summary.indexOf(SummaryRibbon.END);
    assertFalse(end < 0, summary);
    var ribbon = summary.substring(0, end);
    var card = ribbon.indexOf("> [!");
    var afterCard = card < 0 ? ribbon : ribbon.substring(ribbon.indexOf("\n\n", card));
    return afterCard.lines().filter(line -> line.startsWith("> ")).toList();
  }
}
