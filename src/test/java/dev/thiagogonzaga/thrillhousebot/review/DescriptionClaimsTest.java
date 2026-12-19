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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.FileChange;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/**
 * #1701: which findings {@link DescriptionClaims} reads as about the PR text. Only one whose title
 * names the PR text, and only the passages a cue naming the PR text attributes to it: a code defect
 * that quotes another document, a thread reply or the code itself keeps the content check, so the
 * model's {@code resolved} alone cannot close it.
 */
class DescriptionClaimsTest {

  /**
   * The PR text of the review that follows: it holds none of the passages quoted below, so a
   * finding read as about it would read as withdrawn, and close on the model's {@code resolved}.
   */
  static final String PR_TEXT =
      PromptSections.prContext(
          "Add a timeout input and retry handling",
          "Adds a `timeout` input to the action.\n\nNo behaviour change for existing users.");

  /** A code defect that quotes another artifact's description: an action input's. */
  static final ReviewResponse.Finding INPUT_DESCRIPTION =
      ReviewResponse.Finding.builder()
          .risk("medium")
          .confidence("high")
          .file("src/main.js")
          .line(10)
          .title("Timeout input is applied as milliseconds")
          .description(
              "The `timeout` input's description says \"in seconds\", but `run()` passes the value"
                  + " straight to `setTimeout`, which takes milliseconds, so `timeout: 30` aborts the"
                  + " upload after 30 ms.")
          .suggestionOld("setTimeout(abort, core.getInput('timeout'));")
          .build();

  /** A code defect that quotes the code's own message after a clause-leading "says". */
  static final ReviewResponse.Finding CODE_MESSAGE =
      ReviewResponse.Finding.builder()
          .risk("medium")
          .confidence("high")
          .file("src/save.js")
          .line(22)
          .title("Upload failure is reported as success")
          .description(
              "The linked issue asks for failures to surface. `save()` catches the upload error and"
                  + " drops it, but says \"Saved successfully\" to the user anyway.")
          .suggestionOld("} catch (e) { notify('Saved successfully'); }")
          .build();

  /** An unmet linked-issue criterion that quotes a sentence the author deleted. */
  static final ReviewResponse.Finding LINKED_ISSUE =
      ReviewResponse.Finding.builder()
          .risk("medium")
          .confidence("medium")
          .file("src/upload.js")
          .line(40)
          .title("Linked issue #12: uploads are not retried on 503")
          .description(
              "The linked issue requires a retry on a 503, and the PR description says \"retries the"
                  + " upload\", but `upload()` returns on the first failed response and never"
                  + " retries.")
          .suggestionOld("if (!res.ok) return res;")
          .build();

  /** A race that quotes the author's reply on a thread as the author's claim. */
  static final ReviewResponse.Finding RACE =
      ReviewResponse.Finding.builder()
          .risk("medium")
          .confidence("high")
          .file("src/Server.java")
          .line(55)
          .title("Request counter is updated without synchronization")
          .description(
              "The author claims \"handlers never run concurrently\", but `Server.start` hands each"
                  + " request to a cached thread pool, so `count++` in `handle()` races and loses"
                  + " updates.")
          .suggestionOld("count++;")
          .build();

  private static final Path CORPUS = Path.of("src/test/resources/followup/corpus");
  private static final ObjectMapper MAPPER = TestMappers.strict();

  /** The finding the corpus pull request {@code pr} stored under {@code title}. */
  private static ReviewResponse.Finding corpusFinding(String pr, String title) throws IOException {
    for (var round :
        MAPPER.readTree(Files.readString(CORPUS.resolve(pr + ".json"))).get("rounds")) {
      for (var finding : round.get("findings")) {
        if (title.equals(finding.path("title").asString())) {
          return MAPPER.treeToValue(finding, ReviewResponse.Finding.class);
        }
      }
    }
    throw new AssertionError(pr + " stores no finding titled " + title);
  }

  /**
   * What the screen makes of the model's {@code resolved} on a file unchanged since it was raised.
   */
  private static ReviewResponse.PreviousFindingStatus screened(
      ReviewResponse.Finding finding, String prText) {
    var key = SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title());
    var diff =
        new DiffLineResolver(
            Map.of(finding.file(), "@@ -1,1 +1,1 @@\n+" + finding.suggestionOld()),
            List.of(finding.file()),
            DiffLineResolver.HeadFiles.NONE,
            (round, path) -> FileChange.UNCHANGED);
    return new ModelStatusScreen(
            new PriorListing(List.of(finding), List.of(0), 1), diff, Map.of(), prText)
        .screen(List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed", key)))
        .getFirst();
  }

  private static ReviewResponse.Finding titled(String title, String description) {
    return ReviewResponse.Finding.builder()
        .risk("medium")
        .confidence("high")
        .file("src/main.js")
        .line(10)
        .title(title)
        .description(description)
        .suggestionOld("run();")
        .build();
  }

  // --- L3-V1-01: a code finding's resolved is held as before ---

  @Test
  void theReviewersCodeFindingsAreHeldToTheirFile() {
    for (var finding : List.of(INPUT_DESCRIPTION, CODE_MESSAGE, LINKED_ISSUE, RACE)) {
      assertFalse(DescriptionClaims.withdrawn(finding, PR_TEXT), finding.title());
      assertFalse(DescriptionClaims.stillHeld(finding, PR_TEXT), finding.title());
      var status = screened(finding, PR_TEXT);
      assertEquals("unresolved", status.status(), finding.title());
      assertEquals(ModelStatusScreen.CONTRADICTED_NOTE, status.note(), finding.title());
    }
  }

  /**
   * Under a title that names the PR text, a quote counts only when a cue naming the PR text, its
   * description, title or body attributes it: not an input's description, not the author, not a
   * claim verb opening a clause.
   */
  @Test
  void onlyACueThatNamesThePrTextAttributesAQuote() {
    var title = "PR description promises upload behaviour the action does not have";
    for (var description :
        List.of(
            "The `timeout` input's description says \"in seconds\", but `run()` passes the value"
                + " to `setTimeout` as milliseconds.",
            "The author claims \"handlers never run concurrently\", but `Server.start` hands each"
                + " request to a cached thread pool.",
            "`save()` catches the upload error and drops it, but says \"Saved successfully\" to"
                + " the user anyway.")) {
      assertFalse(DescriptionClaims.withdrawn(titled(title, description), PR_TEXT), description);
    }
    for (var description :
        List.of(
            "The PR description says \"retries the upload three times\", but `upload()` never"
                + " retries.",
            "The pull request description states: \"retries the upload three times\".",
            "The PR states \"retries the upload three times\", but `upload()` never retries.")) {
      assertTrue(DescriptionClaims.withdrawn(titled(title, description), PR_TEXT), description);
    }
  }

  /**
   * A defect in code that handles the pull request's own text names that text without saying what
   * it claims. Only the PR text stating or claiming something reads as its claim: a title or a cue
   * that merely names the PR description, or has the PR reading something, does not.
   */
  @Test
  void aFindingAboutCodeThatHandlesThePrTextIsNotRead() {
    for (var finding :
        List.of(
            titled(
                "PR description reaches the status screen still fenced",
                "FindingPipeline passes the PR description to \"screenModelStatuses\" without"
                    + " unfencing it."),
            titled(
                "PR reads the timeout from the environment unchecked",
                "The PR reads \"TIMEOUT_MS\" and never checks that it is a number."))) {
      assertFalse(DescriptionClaims.withdrawn(finding, PR_TEXT), finding.title());
      assertEquals(
          ModelStatusScreen.CONTRADICTED_NOTE, screened(finding, PR_TEXT).note(), finding.title());
    }
  }

  /**
   * Two parts of the PR text named together take a plural verb: "PR title and description say",
   * "the PR's title and body state". Read as the PR text's claim, in the title and before a quote
   * alike. One noun before an uninflected verb ("PR state") is no claim, and neither is a compound
   * subject that names no PR.
   */
  @Test
  void twoPartsOfThePrTextNamedTogetherTakeAPluralClaimVerb() {
    for (var title :
        List.of(
            "PR title and description say retries the code does not have",
            "The PR's title and body state retries the code does not have",
            "Pull request title or description claim retries the code does not have",
            "PR description and title promised retries the code does not have",
            "PR title and its description said retries the code does not have",
            "PR title and PR description say retries the code does not have",
            "The PR and its description state retries the code does not have")) {
      var finding =
          titled(
              title,
              "The PR title and description say \"retries the upload three times\", but"
                  + " `upload()` never retries.");
      assertTrue(DescriptionClaims.withdrawn(finding, PR_TEXT), title);
      assertTrue(
          DescriptionClaims.stillHeld(
              finding,
              PromptSections.prContext("Retry the upload", "Retries the upload three times.")),
          title);
    }
    for (var title :
        List.of(
            "PR state is not refreshed after a merge",
            "PR title and description reach the status screen still fenced",
            "The title and description say retries the code does not have")) {
      assertFalse(DescriptionGapScreen.namesPrText(title), title);
    }
  }

  /** A finding quoting an arrow and a sentence of the description. */
  private static final ReviewResponse.Finding ARROW_AND_RETRIES =
      titled(
          "PR description states retry behaviour the code does not have",
          "The PR description says \"=>\" marks each retry, and the PR description says"
              + " \"retries the upload three times\", but `upload()` never retries.");

  /**
   * A quoted passage with no letter or digit is looked up word for word. The author dropped the
   * sentence and kept the arrow: the arrow still holds the finding.
   */
  @Test
  void aQuoteWithNoWordHoldsTheFindingWhereTheTextHasItWordForWord() {
    var arrowKept =
        PromptSections.prContext("Retry the upload", "Each retry is marked => in the log.");
    var arrowShown =
        PromptSections.prContext("Retry the upload", "Each retry is marked =&gt; in the log.");

    for (var text : List.of(arrowKept, arrowShown)) {
      assertTrue(DescriptionClaims.stillHeld(ARROW_AND_RETRIES, text), text);
      assertFalse(DescriptionClaims.withdrawn(ARROW_AND_RETRIES, text), text);
    }
  }

  /** A quote with no letter or digit the text does not have holds nothing. */
  @Test
  void aQuoteWithNoWordTheTextLacksHoldsNothing() {
    var arrowGone = PromptSections.prContext("Retry the upload", "Each retry is logged.");
    var onlyTheArrow =
        titled(
            "PR description states an arrow the code does not draw",
            "The PR description says \"=>\" marks each retry, but the log prints nothing.");

    assertFalse(DescriptionClaims.stillHeld(ARROW_AND_RETRIES, arrowGone));
    assertTrue(DescriptionClaims.withdrawn(ARROW_AND_RETRIES, arrowGone));
    assertFalse(DescriptionClaims.stillHeld(onlyTheArrow, arrowGone));
    assertFalse(DescriptionClaims.withdrawn(onlyTheArrow, arrowGone), "too short to show it went");
    // A blank passage is in every text, so it holds nothing either.
    var blank =
        titled(
            "PR description states a separator the code does not print",
            "The PR description says \" \" separates each retry, but the log joins them.");
    assertFalse(DescriptionClaims.stillHeld(blank, arrowGone));
  }

  /**
   * A passage is looked up in the PR's title and description, not in the labels the prompt puts
   * before them: a ":" only those labels hold is gone, and holds nothing.
   */
  @Test
  void theLabelsBeforeTheTitleAndDescriptionHoldNothing() {
    var text = PromptSections.prContext("Release notes", "Ships the release on time.");
    var colon =
        titled(
            "PR description states a separator the code does not print",
            "The PR description says \":\" separates each field, but the log uses a tab.");
    var colonAndWords =
        titled(
            "PR description states a separator the code does not print",
            "The PR description says \":\" separates each field, and the PR description says"
                + " \"fields are colon separated\", but the log uses a tab.");

    assertFalse(DescriptionClaims.stillHeld(colon, text));
    assertFalse(DescriptionClaims.withdrawn(colon, text), "too short to show it went");
    assertFalse(DescriptionClaims.stillHeld(colonAndWords, text));
    assertTrue(DescriptionClaims.withdrawn(colonAndWords, text));
    assertFalse(DescriptionClaims.stillHeld(colon, PromptSections.prContext("Release", null)));
    assertFalse(DescriptionClaims.stillHeld(colon, PromptSections.prContext(null, "Ships it.")));
    // A ":" the title or the description holds still holds the finding.
    assertTrue(
        DescriptionClaims.stillHeld(colon, PromptSections.prContext("Release: notes", null)));
    assertTrue(DescriptionClaims.stillHeld(colon, PromptSections.prContext(null, "Fields: a, b.")));
    assertTrue(
        DescriptionClaims.stillHeld(
            colon, PromptSections.prContext("Release notes", "Fields are joined by \":\".")));
  }

  /**
   * A quote that opens with one of those labels is looked up without it, as the text is: a title or
   * description quoted as the prompt shows it holds the finding while the PR text still says it,
   * and only then. A one-word quote only a label holds is gone.
   */
  @Test
  void aQuoteThatOpensWithALabelIsLookedUpWithoutIt() {
    var text = PromptSections.prContext("Release notes for v2", "Ships the release notes.");
    var renamed = PromptSections.prContext("Release notes", "Ships the page.");
    for (var quote :
        List.of(
            "Title: Release notes for v2",
            "title: Release notes for v2",
            " Title: Release notes for v2",
            "Description: Ships the release notes",
            "description: Ships the release notes")) {
      var finding =
          titled(
              "PR description states a release the page does not show",
              "The PR description states \"" + quote + "\", but the page shows none.");
      assertTrue(DescriptionClaims.stillHeld(finding, text), quote);
      assertTrue(DescriptionClaims.withdrawn(finding, renamed), quote);
    }
    var oneWord =
        titled(
            "PR description states a heading the page does not show",
            "The PR description says \"Description\" heads the page, but the page has none.");
    assertFalse(DescriptionClaims.stillHeld(oneWord, text));
  }

  /** A finding with no title says nothing of the PR text, whatever its description quotes. */
  @Test
  void aFindingWithNoTitleIsNotRead() {
    var untitled =
        titled(
            null,
            "The PR description says \"retries the upload three times\", but `upload()` never"
                + " retries.");

    assertFalse(DescriptionClaims.withdrawn(untitled, PR_TEXT));
    assertFalse(DescriptionClaims.stillHeld(untitled, PR_TEXT));
  }

  /**
   * The known limit: a title that names the PR text and a quote the PR text never held, which takes
   * two mistakes of the model's. It reads as withdrawn, so the model's {@code resolved} stands.
   */
  @Test
  void aPrNamingTitleThatQuotesWhatThePrNeverSaidReadsAsWithdrawn() {
    var invented =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("src/Cache.java")
            .line(12)
            .title("Cache is unbounded although the PR description says \"bounded by size\"")
            .description("`Cache.put` never evicts, so memory grows with every distinct key.")
            .suggestionOld("map.put(key, value);")
            .build();

    assertTrue(DescriptionClaims.withdrawn(invented, PR_TEXT));
  }

  // --- L3-V1-04: a passage still in the text holds the finding, however short ---

  /** A finding quoting two passages of the description: one word, then a phrase. */
  private static ReviewResponse.Finding cacheClaims(String word) {
    return ReviewResponse.Finding.builder()
        .risk("low")
        .confidence("high")
        .file("src/Cache.java")
        .line(3)
        .title("PR description states cache behaviour the code does not have")
        .description(
            "The PR description says the cache is \""
                + word
                + "\", and the PR description says it \"drains on shutdown\". `Cache` evicts at 100"
                + " entries and never drains.")
        .suggestionOld("evictAt(100);")
        .build();
  }

  /**
   * The author drops "drains on shutdown" and keeps "unbounded". A one-word passage is too short to
   * show it was taken out, but one still in the text holds the finding as a longer one does.
   */
  @Test
  void aOneWordPassageStillInTheTextHoldsTheFinding() {
    var both =
        PromptSections.prContext(
            "Add a cache",
            "The cache is unbounded by design. It drains on shutdown and keeps nothing on disk.");
    var edited =
        PromptSections.prContext(
            "Add a cache", "The cache is unbounded by design. It keeps nothing on disk.");
    var finding = cacheClaims("unbounded");

    for (var text : List.of(both, edited)) {
      assertTrue(DescriptionClaims.stillHeld(finding, text), text);
      assertFalse(DescriptionClaims.withdrawn(finding, text), text);
      assertEquals(ModelStatusScreen.DESCRIPTION_HELD_NOTE, screened(finding, text).note(), text);
    }
  }

  /** A one-word passage is held by that word, not by a longer word it is part of. */
  @Test
  void aOneWordPassageIsNotHeldByALongerWordThatHoldsIt() {
    var edited =
        PromptSections.prContext(
            "Add a cache", "The cache is unbounded by design. It keeps nothing on disk.");
    var finding = cacheClaims("bounded");

    assertFalse(DescriptionClaims.stillHeld(finding, edited));
    assertTrue(DescriptionClaims.withdrawn(finding, edited));
  }

  // --- L3-V1-05: markup in the PR text ---

  /**
   * The #1647 description as it stood when the finding was raised, with its date written as given.
   */
  private static String staleWithDate(String written) {
    return PromptSections.prContext(
        Pr1647Fixture.PR_TITLE,
        Pr1647Fixture.body(Pr1647Fixture.STALE).replace("dated 2026-12-04", written));
  }

  /** GitHub shows each of these as "dated 2026-12-04": the description still holds the date. */
  @Test
  void markupAroundTheQuotedWordsStillHoldsTheFinding() {
    for (var written :
        List.of(
            "dated <b>2026-12-04</b>",
            "dated <sub>2026-12-04</sub>",
            "dated&nbsp;2026-12-04",
            "dated <!-- x --> 2026-12-04",
            "dated &#50;026-12-&#x30;4",
            "<p>dated</p> 2026-12-04",
            "Release preparation for v0.10.0, [dated](https://example.com/notes) 2026-12-04",
            "[dated][notes] 2026-12-04",
            "[dated][] 2026-12-04",
            "dated <span\nclass=\"d\">2026-12-04</span>",
            "[see\ndated](https://example.com/n) 2026-12-04",
            "[dated](https://example.com/n\n) 2026-12-04",
            // A '<' in prose that opens no tag CommonMark would read leaves the text as it is.
            "Retries while attempts<max\ndated&nbsp;2026-12-04 and delay>0",
            "Retries while attempts<max\ndated &#50;026-12-04 and delay>0",
            "Retries while n<max\nRelease dated&nbsp;2026-12-04, delay>0",
            // A quote in a code span opens no value that runs over a second line ending.
            """
            Fixes `<img alt="` so the
            release [dated](https://example.com/n) 2026-12-04 no longer
            breaks on `">`""",
            """
            Fixes `<img alt="` so the
            release dated&nbsp;2026-12-04 no longer
            breaks on `">`""",
            """
            Fixes alt text such as `<img alt="`:
            - Release [dated](https://example.com/n) 2026-12-04
            - `">` is escaped""",
            "`<img alt=\"`\n> dated&nbsp;2026-12-04\n`\">`")) {
      var text = staleWithDate(written);
      assertTrue(DescriptionClaims.stillHeld(Pr1647Fixture.FINDING, text), written);
      assertFalse(DescriptionClaims.withdrawn(Pr1647Fixture.FINDING, text), written);
    }
  }

  @Test
  void markupAroundTheNewDateDoesNotHoldTheWithdrawnOne() {
    var text =
        PromptSections.prContext(
            Pr1647Fixture.PR_TITLE,
            Pr1647Fixture.body(Pr1647Fixture.FIXED)
                .replace("dated 2026-12-08", "dated <b>2026-12-08</b> &amp; <!-- signed -->"));

    assertTrue(DescriptionClaims.withdrawn(Pr1647Fixture.FINDING, text));
  }

  /**
   * Reading markup can take text out (a comparison read as a tag), so a passage the text holds as
   * written is held whatever the markup reading leaves.
   */
  @Test
  void aPassageTheTextHoldsAsWrittenIsHeldWhateverTheMarkupReadingLeaves() {
    var text =
        PromptSections.prContext(
            "Retry the upload", "Retries while attempts<max and delay>0, then gives up.");
    var finding =
        titled(
            "PR description states a retry rule the code does not follow",
            "The PR description says it retries \"while attempts<max and delay>0\", but"
                + " `upload()` stops after one attempt.");

    assertTrue(DescriptionClaims.stillHeld(finding, text));
  }

  /**
   * The whole check stays quick on a large text whose markup never closes. The markup reading's own
   * pace is timed on texts ten times larger in {@link MarkupTextTest}, where a scan from each
   * bracket to the end of the text would show.
   */
  @Test
  void readingMarkupStaysLinearOnALargeText() {
    var junk =
        List.of(
            "<!--" + "x".repeat(400_000),
            "<a".repeat(200_000),
            "<b x=\"".repeat(100_000),
            "&#x4".repeat(200_000),
            "&" + "n".repeat(400_000),
            "[a](".repeat(100_000),
            "[a][".repeat(100_000),
            "[".repeat(400_000),
            "[" + "a".repeat(400_000) + "](",
            "<span\n".repeat(100_000),
            "[a\n".repeat(100_000),
            "[a\nb](".repeat(100_000),
            "<b" + " x".repeat(200_000));
    assertTimeoutPreemptively(
        Duration.ofSeconds(20),
        () -> {
          for (var body : junk) {
            var text = PromptSections.prContext(Pr1647Fixture.PR_TITLE, "dated 2026-12-04 " + body);
            assertTrue(DescriptionClaims.stillHeld(Pr1647Fixture.FINDING, text));
            var dropped = PromptSections.prContext(Pr1647Fixture.PR_TITLE, body);
            assertTrue(DescriptionClaims.withdrawn(Pr1647Fixture.FINDING, dropped));
          }
        });
  }

  // --- The stated limits ---

  /**
   * What the docs state: the check reads English, needs a passage long enough to show it went, is
   * read from the title and from a quote a PR-text claim verb introduces, nothing else, and reads a
   * passage the text holds in other characters or other words as gone.
   */
  @Test
  void theStatedLimitsHold() {
    for (var unread :
        List.of(
            // A finding written in Portuguese, with review.language: pt-BR.
            titled(
                "A descrição do PR afirma uma data de lançamento diferente",
                "A descrição do PR afirma \"lançada em 4 de dezembro\", mas o pom.xml diz 8."),
            // A title with no PR named, and one with a word between the name and the verb.
            titled(
                "Description claims retries the code does not have",
                "The PR description says \"retries the upload three times\"."),
            titled(
                "PR description still says the release is dated 2026-12-04",
                "The PR description says \"retries the upload three times\"."),
            // A paraphrase, and a quote after a bare "the description says", attribute nothing.
            titled(
                "PR description states retries the code does not have",
                "The PR description says the upload is retried three times, but `upload()` never"
                    + " retries."),
            titled(
                "PR description states retries the code does not have",
                "The description says \"retries the upload three times\", but `upload()` never"
                    + " retries."),
            // A value in backticks is no quote.
            titled(
                "PR description states a different release date than the diff adds",
                "The PR description says the release is `dated 2026-12-04`, not 2026-12-08."),
            // Its only passage is one word, too short to show it was taken out.
            titled(
                "PR description states the cache is unbounded",
                "The PR description says the cache is \"unbounded\", but `Cache` evicts at 100."))) {
      assertFalse(DescriptionClaims.withdrawn(unread, PR_TEXT), unread.title());
      assertEquals(
          ModelStatusScreen.CONTRADICTED_NOTE, screened(unread, PR_TEXT).note(), unread.title());
    }
    // The over-reach left: a code defect framed as what the PR states closes on a description
    // edit and one mistaken resolved.
    var overReach =
        titled(
            "Pull request states retries are idempotent but submit() is not",
            "The pull request states \"retries are idempotent\", but `submit()` charges twice on a"
                + " retry.");
    assertTrue(DescriptionClaims.withdrawn(overReach, PR_TEXT));
    // A passage the text holds in other characters, or in other words, reads as gone.
    for (var written :
        List.of(
            "dated \uFF12\uFF10\uFF12\uFF16-\uFF11\uFF12-\uFF10\uFF14",
            "released on December 4, 2026")) {
      assertTrue(
          DescriptionClaims.withdrawn(Pr1647Fixture.FINDING, staleWithDate(written)), written);
    }
  }

  /**
   * The stated limits of reading markup: GitHub shows each of these as "dated 2026-12-04", but here
   * the date reads as gone, so a {@code resolved} the model reports by mistake stands.
   */
  @Test
  void markdownReadOtherwiseThanGitHubReadsItLeavesTheQuoteGone() {
    var written =
        new ArrayList<>(
            List.of(
                "[see the\nrelease notes\ndated](https://example.com/n) 2026-12-04",
                "[see [the notes] dated](https://example.com/n) 2026-12-04",
                "[dated](https://example.com/a[1]) 2026-12-04",
                "[dated](\nhttps://example.com/n\n) 2026-12-04",
                "[x][dated](https://example.com/n) 2026-12-04",
                "dated <span title=\"a<b\">2026-12-04</span>",
                "dated <span title=\"a\nb\nc\">2026-12-04</span>",
                "<img alt=\"x\n> dated&nbsp;2026-12-04\">",
                "Fixes `<img alt=\"` so the release [dated](https://example.com/n) 2026-12-04\nno"
                    + " longer breaks on `\">`",
                "dated <!DOCTYPE html> 2026-12-04",
                // In an HTML block GitHub's HTML parser reads these as tags.
                "\n<p>Release dated <a href=https://x.io/r?v=2>2026-12-04</a></p>\n",
                "\n<div>\ndated <https://example.com/n> 2026-12-04\n</div>\n"));
    for (var name : List.of("ensp", "emsp", "thinsp", "ndash", "mdash")) {
      written.add("dated&" + name + ";2026-12-04");
    }
    for (var form : written) {
      assertTrue(DescriptionClaims.withdrawn(Pr1647Fixture.FINDING, staleWithDate(form)), form);
    }
  }

  // --- L3-V1-03: a code defect that cites the description as its intent ---

  /**
   * The corpus findings whose titles say what the PR claims are read; those whose titles state a
   * code defect, quoting the description only as the intent, are held to their file whatever the
   * description says. The text here holds none of their quotes, as after the author deleted them.
   */
  @Test
  void corpusFindingsAboutWhatThePrClaimsAreReadAndCodeDefectsThatCiteItAreNot()
      throws IOException {
    var text = PromptSections.prContext("Release notes", "Ships the release.");
    for (var claim :
        List.of(
            corpusFinding(
                "pr302",
                "PR claims a --dry-run flag, but the program parses no arguments and implements"
                    + " none"),
            corpusFinding(
                "pr294",
                "PR description claims payment-lookup retries that no added code implements"))) {
      assertTrue(DescriptionClaims.withdrawn(claim, text), claim.title());
      assertEquals("resolved", screened(claim, text).status(), claim.title());
    }
    for (var defect :
        List.of(
            corpusFinding(
                "pr294", "Invoice numbering lives only in memory and restarts from 00001"),
            corpusFinding(
                "pr303",
                "One line longer than 4096 bytes aborts the whole run instead of being skipped"),
            corpusFinding(
                "pr302",
                "notify_send does not queue an SMS for delivery; it only prints to stdout"))) {
      assertFalse(DescriptionClaims.withdrawn(defect, text), defect.title());
      assertEquals(
          ModelStatusScreen.CONTRADICTED_NOTE, screened(defect, text).note(), defect.title());
    }
  }
}
