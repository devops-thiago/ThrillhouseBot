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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiReviewService;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.review.ai.SummaryVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenCounter;
import dev.thiagogonzaga.thrillhousebot.review.ai.TruncatedResponseSalvager;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Which {@code file:line} mentions of a finding's description follow it when it is placed on
 * another line, and which stay because they quote the code of the line they name (#1706).
 */
class LineMentionsPlacementTest {

  private static final String FILE = "src/main/Foo.java";

  /** Line 42 is the branch, line 45 the call a suggestion quotes. */
  private static final String PATCH =
      """
      @@ -40,3 +40,9 @@
           lock();
      +    validate(customer);
      +    if (customer.isBlank() || retries > 2) {
      +      return;
      +    }
      +    save(customer, order.id());
      +    audit(order);
       }
       // end
      """;

  private static final String SAVE = "save(customer, order.id());";

  private final FindingPipeline pipeline =
      FindingPipelines.of(
          mock(AiReviewService.class),
          FindingScreens.of(
              mock(FindingQuoteValidator.class),
              mock(FrameworkFalsePositiveFilter.class),
              mock(FindingDeduplicator.class),
              mock(FindingVerificationService.class),
              new VerifierRejectionMemory(),
              mock(DiffBudgetPlanner.class),
              new TokenCounter()),
          mock(FindingDeduplicator.class),
          mock(FollowUpAnalyzer.class),
          TestMappers.strict(),
          BotIdentity.of("thrillhousebot"),
          mock(DiffBudgetPlanner.class),
          new TokenCounter(),
          mock(ReviewTokenLedger.class),
          new TruncatedResponseSalvager(TestMappers.strict()),
          ReviewDimensionRouter.disabled(),
          SecurityScan.disabled(),
          SummaryVerificationService.disabled(),
          mock(ModelRouter.class));

  private ReviewResponse.Finding placed(
      String patch, String file, int line, String suggestionOld, String description) {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("medium")
            .file(file)
            .line(line)
            .title("Title")
            .description(description)
            .suggestionOld(suggestionOld)
            .build();
    return pipeline
        .populateMissingAnchors(
            ReviewResponse.builder().findings(List.of(finding)).build(),
            new DiffLineResolver(Map.of(file, patch)))
        .findings()
        .getFirst();
  }

  /** The description after a finding cited at line 42 is moved onto the call on line 45. */
  private String movedTo45(String description) {
    var placed = placed(PATCH, FILE, 42, SAVE, description);
    assertEquals(45, placed.line());
    return placed.description();
  }

  /**
   * ThrillhouseBot-test#292: the finding is about the branch on line 71, its suggestion replaces
   * the assignment on line 57, and its description cites both.
   */
  @Test
  void aMentionThatQuotesTheOldLinesCodeStaysOnTheOldLine() throws IOException {
    var patch = Files.readString(Path.of("src/test/resources/review/pr292/handler.go.patch"));
    var description =
        "sanitizeLane turns any value that fails the lane pattern into an empty string, and the"
            + " consumer then treats empty as 'no filter': go/handler.go:57 reads"
            + " `lane := sanitizeLane(r.URL.Query().Get(\"lane\"))` and sanitizeLane"
            + " (go/handler.go:14-20) returns \"\" whenever `!laneIDPattern.MatchString(id)`; the"
            + " scan loop in go/handler.go:71 then branches on `if lane == \"\" || l == lane {`."
            + " The filter silently widens.";

    var placed =
        placed(
            patch,
            "go/handler.go",
            71,
            "lane := sanitizeLane(r.URL.Query().Get(\"lane\"))",
            description);

    assertEquals(57, placed.line());
    assertEquals(description, placed.description());
    var agentPrompt = AgentPromptBlock.render(Finding.fromAiResponse(placed), true);
    assertTrue(agentPrompt.contains("the scan loop in go/handler.go:71 then branches on"));
    assertTrue(agentPrompt.contains("Scope: `go/handler.go:57`"));
  }

  @Test
  void aMentionThatQuotesNothingFromTheOldLineIsMoved() {
    assertEquals(
        "The write at Foo.java:45 is not checked.",
        movedTo45("The write at Foo.java:42 is not checked."));
    assertEquals(
        "Foo.java:45 calls `save(customer, order.id())`.",
        movedTo45("Foo.java:42 calls `save(customer, order.id())`."));
  }

  /** The agent prompt is written from the placed description, so a moved mention agrees too. */
  @Test
  void theAgentPromptNamesTheMovedLine() {
    var placed = placed(PATCH, FILE, 42, SAVE, "The write at Foo.java:42 is not checked.");

    var agentPrompt = AgentPromptBlock.render(Finding.fromAiResponse(placed), true);

    assertTrue(agentPrompt.contains("The write at Foo.java:45 is not checked."));
    assertFalse(agentPrompt.contains(":42"));
  }

  /** Line 50 is outside the diff, so nothing shows what it holds. */
  @Test
  void aFindingSnappedToTheNearestLineHasItsMentionMoved() {
    var placed = placed(PATCH, FILE, 50, null, "Foo.java:50 closes with `// end of file`.");

    assertEquals(48, placed.line());
    assertEquals("Foo.java:48 closes with `// end of file`.", placed.description());
  }

  /** The quoted code is in the diff, but the line the finding cites is not. */
  @Test
  void anOldLineTheDiffDoesNotShowKeepsNoMention() {
    var placed = placed(PATCH, FILE, 200, SAVE, "Foo.java:200 checks `customer.isBlank()` first.");

    assertEquals(45, placed.line());
    assertEquals("Foo.java:45 checks `customer.isBlank()` first.", placed.description());
  }

  /** One text numbers its lines one way, so a mention beside no quote stays with one that does. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Foo.java:42 is `if (customer.isBlank() || retries > 2) {`. Foo.java:42 returns early.",
        "Foo.java:42 returns before the write. The guard is `retries > 2` (Foo.java:42).",
        "- Foo.java:42 tests `retries > 2`\n- Foo.java:42 returns",
      })
  void aMentionBesideNoQuoteStaysWithOneThatQuotesTheOldLine(String description) {
    assertEquals(description, movedTo45(description));
  }

  /** With each line's code quoted beside the same number, the number is not used one way. */
  @Test
  void aMentionBesideNoQuoteIsMovedWhenAnotherQuotesTheNewCode() {
    assertEquals(
        "Foo.java:45 calls `save(customer, order.id())`; Foo.java:42 returns on `retries > 2`."
            + " See Foo.java:45.",
        movedTo45(
            "Foo.java:42 calls `save(customer, order.id())`; Foo.java:42 returns on"
                + " `retries > 2`. See Foo.java:42."));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The branch `customer.isBlank() || retries > 2` at Foo.java:42 returns early.",
        "`retries > 2` (src/main/Foo.java:42) is never reached.",
        "`Foo.java:42`: `if (customer.isBlank() || retries > 2) {` returns early.",
        "Foo.java:42, e.g. on `retries > 2`, returns early.",
        "Foo.java:42 (return, e.g.) tests `retries > 2`.",
        "Foo.java:42 (the guard) tests `retries > 2`.",
        "Foo.java:42 only checks `isBlank`.",
        "Foo.java:42 tests `if(customer.isBlank()||retries>2){` first.",
        "Foo.java:42 tests ``  if  (customer.isBlank()   || retries > 2) {  `` first.",
        "Foo.java:42 tests `if (customer.isBlank() …` first.",
        "Foo.java:42 tests `if (customer.isBlank(...) {` first.",
        "The value `save(customer, order.id())` stores reaches Foo.java:42, which tests"
            + " `retries > 2`."
      })
  void aQuoteOfTheOldLineKeepsTheMentionHoweverItIsWritten(String description) {
    assertEquals(description, movedTo45(description));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        // On both lines, so it tells neither apart.
        "Foo.java:42 passes `customer` on.",
        // Too short to say which line it is from.
        "Foo.java:42 opens a `{` and drops the `||`.",
        "Foo.java:42 drops `...` and ` `.",
        // Part of a word is not the word.
        "Foo.java:42 reads `isBlan`.",
        // Reordered, so not a quote of the line.
        "Foo.java:42 tests `2 > retries`.",
        // Quoted in another sentence, or not as code.
        "Foo.java:42 is wrong. The guard is `retries > 2`.",
        "Foo.java:42 tests retries > 2.",
        "Foo.java:42 leaves a span `retries > 2 open.",
      })
  void aMentionWithoutAQuoteOnlyTheOldLineHoldsIsMoved(String description) {
    assertEquals(description.replace(":42", ":45"), movedTo45(description));
  }

  /** The closing brace on line 44 is on many lines, so quoting it names none of them. */
  @Test
  void aClosingBraceDoesNotKeepTheMention() {
    assertEquals(
        "Foo.java:45 closes with `}`.",
        placed(PATCH, FILE, 44, SAVE, "Foo.java:44 closes with `}`.").description());
  }

  /** Six characters, blanks aside, are enough to say which line a quote is from; five are not. */
  @Test
  void aQuoteNeedsSixCharacters() {
    var patch =
        """
        @@ -0,0 +1,3 @@
        +if (n > 12) {
        +  stop();
        +save(order);
        """;

    assertEquals(
        "Foo.java:1 tests `n > 12) {`.",
        placed(patch, FILE, 1, "save(order);", "Foo.java:1 tests `n > 12) {`.").description());
    assertEquals(
        "Foo.java:3 tests `n > 12)`.",
        placed(patch, FILE, 1, "save(order);", "Foo.java:1 tests `n > 12)`.").description());
  }

  /** A sentence mark inside quoted code ends no clause. */
  @Test
  void aSemicolonInsideAQuoteDoesNotCutTheClause() {
    var description = "Foo.java:42 replaces `lock(); validate(customer);` and tests `retries > 2`.";

    assertEquals(description, movedTo45(description));
  }

  /** With both lines quoted in one clause, the quote nearest the mention says which it names. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Foo.java:42 calls `save(customer, order.id())` even when `isBlank` is true.",
        "The write `save(customer, order.id())` (Foo.java:42) is unlike the return on `retries > 2`.",
        "Unlike the return on `retries > 2`, the line Foo.java:42 calls `save(customer, order.id())`.",
      })
  void aMentionBesideTheCodeTheFindingMovedToIsMoved(String description) {
    assertEquals(description.replace(":42", ":45"), movedTo45(description));
  }

  @Test
  void aMentionAsFarFromBothQuotesStays() {
    var description = "`save(customer, order.id())` at Foo.java:42 or `retries > 2` is wrong.";
    assertEquals(description, movedTo45(description));
  }

  /** The two mentions stand in one clause, each beside its own quote. */
  @Test
  void eachMentionOfAClauseIsReadByItsOwnNearestQuote() {
    assertEquals(
        "`retries > 2` (Foo.java:42) skips the call `save(customer, order.id())` (Foo.java:45).",
        movedTo45(
            "`retries > 2` (Foo.java:42) skips the call `save(customer, order.id())`"
                + " (Foo.java:42)."));
  }

  /** ThrillhouseBot-test#20, r3763280352, with the line cited two too far. */
  @Test
  void theImageNamedBesideTheMentionMovesIt() {
    var patch =
        """
        @@ -0,0 +1,4 @@
        +FROM alpine:latest AS builder
        +
        +RUN apk add --no-cache zig
        +WORKDIR /src
        """;
    var description =
        "Dockerfile:3 `FROM alpine:latest AS builder` is an unpinned supply-chain reference, and"
            + " line 3 `RUN apk add --no-cache zig` pulls an unpinned package version.";

    var placed = placed(patch, "Dockerfile", 3, "FROM alpine:latest AS builder", description);

    assertEquals(1, placed.line());
    assertEquals(description.replace("Dockerfile:3", "Dockerfile:1"), placed.description());
  }

  /** ThrillhouseBot-test#305, r4928984823, with the line cited two too far. */
  @Test
  void theDocstringNamedBesideTheMentionMovesIt() {
    var file = "python/toollib/mailer.py";
    var patch =
        """
        @@ -0,0 +1,5 @@
        +    def send(self, to, subject, body):
        +        Raises MailerError when ``to`` is not an email address.
        +        \"""
        +        if "@" not in to:
        +            raise MailerError(to)
        """;
    var description =
        "The docstring states `Raises MailerError when ``to`` is not an email address.`"
            + " (python/toollib/mailer.py:4), but the only validation is `if \"@\" not in to:` at"
            + " line 4.";

    var placed =
        placed(
            patch,
            file,
            4,
            "        Raises MailerError when ``to`` is not an email address.",
            description);

    assertEquals(2, placed.line());
    assertEquals(description.replace(".py:4", ".py:2"), placed.description());
  }

  /** Line 41 holds what replaced the quoted code, so a quote of either is of the new place. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Foo.java:42 no longer calls `validate(customer, order)` before `save(customer)`.",
        "Foo.java:42 now calls `process(order)` before `save(customer)`.",
      })
  void aFindingOnRemovedCodeTakesTheMentionsBesideItsCode(String description) {
    var patch =
        """
        @@ -40,5 +40,5 @@
             lock();
        -    validate(customer, order);
        +    process(order);
             save(customer);
             audit(order);
             end();
        """;

    var placed = placed(patch, FILE, 42, "validate(customer, order);", description);

    assertEquals(41, placed.line());
    assertEquals(description.replace(":42", ":41"), placed.description());
  }

  /** The mark that ends a sentence may stand inside its brackets, quotes or emphasis. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "(See Foo.java:42.) The guard `retries > 2` is fine.",
        "**The write at Foo.java:42 is lost.** The guard `retries > 2` does not help.",
        "_Is Foo.java:42 lost?_ The guard `retries > 2` does not help.",
        "It says \"write at Foo.java:42.\" The guard `retries > 2` does not help.",
        "It says “write at Foo.java:42.” The guard `retries > 2` does not help.",
        "Foo.java:42 writes the order, the audit, etc. The guard `retries > 2` does not help.",
        "Foo.java:42 writes the order (and the audit, etc.) The guard `retries > 2` is fine.",
        "Foo.java:42 WRITES THE ORDER, ETC. The guard `retries > 2` does not help.",
        "The write at Foo.java:42 is lost! The guard `retries > 2` does not help.",
        "[See Foo.java:42.] The guard `retries > 2` is fine.",
        "{See Foo.java:42.} The guard `retries > 2` is fine.",
        "It says 'write at Foo.java:42.' The guard `retries > 2` does not help.",
        "It says ‘write at Foo.java:42.’ The guard `retries > 2` does not help.",
        "It says «write at Foo.java:42.» The guard `retries > 2` does not help.",
        // An item of a list or a line of the text, with no mark at its end.
        "- The write at Foo.java:42 is lost\n- The guard is `retries > 2`",
        "The write at Foo.java:42 is lost\r\nThe guard is `retries > 2`",
      })
  void aQuoteInTheNextSentenceDoesNotKeepTheMention(String description) {
    assertEquals(description.replace(":42", ":45"), movedTo45(description));
  }

  /** The finding is about every line it quotes, so code from the second one keeps nothing. */
  @Test
  void codeAnywhereInTheQuotedLinesIsNotTheOldLinesAlone() {
    var patch =
        """
        @@ -0,0 +1,4 @@
        +close(session);
        +flush();
        +write(session);
        +close(session);
        """;

    var placed =
        placed(
            patch,
            "A.java",
            1,
            "write(session);\nclose(session);",
            "A.java:1 calls `close(session)` too early.");

    assertEquals(3, placed.line());
    assertEquals("A.java:3 calls `close(session)` too early.", placed.description());
  }

  @Test
  void rangesAndOtherLinesAreLeftAsWritten() {
    var description =
        "Foo.java:42-44 and Foo.java:41 guard `retries > 2`; Foo.java:42-44 runs first; so does"
            + " Foo.java:42\nto 44.";
    assertEquals(description, movedTo45(description));
  }

  @Test
  void aFindingWithoutADescriptionIsMovedWithoutOne() {
    var placed = placed(PATCH, FILE, 42, SAVE, null);

    assertAll(() -> assertEquals(45, placed.line()), () -> assertNull(placed.description()));
  }
}
