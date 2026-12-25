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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.review.ai.CodeSpans;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.logging.Level;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What {@link UnconfirmedClaims} cuts from a purpose and what it leaves (#1703). */
class UnconfirmedClaimsTest {

  /** Sentences that are a claim and its hedge, the first two as rounds 20 and 21 posted them. */
  private static final String WHOLE =
      """
      The description's claim that the fridge monitor retries a failed probe read three times is not shown by the changed files' declared names; treat it as the author's stated intent only.
      Note that the description's claimed retry with exponential backoff is unconfirmed by the declared code, which only declares a send path on the sink.
      The description's claim that it retries is not shown by the changed files' declared names, so treat it as the author's stated intent only.
      The PR description’s claims about retries are not confirmed by the listed files.
      The pull request description's claim of a retry was not confirmed from the changed files.
      The author's claimed `--dry-run` flag cannot be verified from the declared names.
      The linked issue's claim that totals drift remains unverified by the list of changed files.
      The described retry with jitter is unconfirmed by the files listed!
      The described retries are not shown in the changed files
      The claimed daily limit cannot be confirmed by the files listed.
      The described retry is only the author's stated intent.
      The described retries are the author's stated intent only.
      However, the described retry is unconfirmed by the files listed.
      Based on the changed files, the described retry is unconfirmed by the declared names.
      From the changed files alone, the described retry cannot be confirmed by the declared names.
      """;

  /** A sentence and what is left of it, parted by "=>". */
  private static final String CLOSING =
      """
      The description says the service sends codes to riders by SMS and supports a --dry-run flag; the changed code shows a notification module and a command-line entry point, but the flag itself is unconfirmed by the files listed. => The description says the service sends codes to riders by SMS and supports a --dry-run flag; the changed code shows a notification module and a command-line entry point.
      Adds a fridge monitor and a Dockerfile, even though the described retry is unconfirmed by the files listed. => Adds a fridge monitor and a Dockerfile.
      Adds a queue and a worker; even though the described retry is unconfirmed by the files listed. => Adds a queue and a worker.
      This change adds a notifier, though the described limit is not confirmed by the changed files. => This change adds a notifier.
      The change introduces a queue, although the described retry is not shown in the changed files. => The change introduces a queue.
      This pull request creates a queue; however, the described retry is unconfirmed by the files listed. => This pull request creates a queue.
      The pull request adds a queue, but the retry is unconfirmed by the files listed. => The pull request adds a queue.
      Introduces an SMS notifier; the described daily limit is not shown by the changed files. => Introduces an SMS notifier.
      Creates a `queue, but` type, but the `--dry-run` flag is unconfirmed by the files listed! => Creates a `queue, but` type!
      Adds a queue ([docs](https://x.y)), but the described retry is unconfirmed by the files listed => Adds a queue ([docs](https://x.y))
      Adds a queue; the described retry is not shown by the files listed; treat it as the author's stated intent only. => Adds a queue.
      Adds a queue, so treat it as the author's stated intent only. => Adds a queue.
      Adds a migration (V42), an entity and a repository, but the described cleanup job is unconfirmed by the files listed. => Adds a migration (V42), an entity and a repository.
      Adds a queue, a worker and CI etc., but the described retry is unconfirmed by the files listed. => Adds a queue, a worker and CI etc.
      """;

  /** Sentences that name the evidence and stay: cutting them would lose or break a statement. */
  private static final String KEPT =
      """
      Adds an SMS notifier and a command-line entry point.
      Marks unconfirmed bookings as expired after 15 minutes.
      The description says send now retries.
      The description says the monitor retries; treat it as the author's stated intent only.
      As issue #12 asks, adds an SMS notifier and a CLI, but the described retry is unconfirmed by the files listed.
      The issue asks for a queue, and a new worker drains it, but the described retry is unconfirmed by the files listed.
      The description says all is covered; the changed code shows only a sink, but the described retry is unconfirmed by the files listed.
      The description says it sends codes; the changed code shows a sink that supports the issue, but the flag is unconfirmed by the files listed.
      Adds support for SMS, but the described retry is unconfirmed by the files listed.
      Adds a queue, for example, but the described retry is unconfirmed by the files listed.
      Adds a queue for; the described retry is unconfirmed by the files listed.
      Adds two parts: a queue; the described retry is unconfirmed by the files listed.
      Adds a CLI with one exception; the claimed flag is unconfirmed by the files listed.
      Adds a worker that resends mail, but the described cap is unconfirmed by the files listed.
      The author's claim of a leak led to a rule on what is unconfirmed by the files listed.
      Fixes the summary when the issue is linked but the described behaviour is unconfirmed by the files listed.
      Fixes the summary when the issue is linked, but the described behaviour is unconfirmed by the files listed.
      Holds a seat where the card is valid, but the claimed seat is unconfirmed by the files listed.
      Not only adds a queue, but the described retry is unconfirmed by the files listed.
      Although the change adds a queue; the described retry is unconfirmed by the files listed.
      The issue says the summary praises the change, although the described behaviour is unconfirmed by the changed files.
      Adds a queue and, in addition; the described retry is unconfirmed by the files listed.
      Adds a queue; however; the described retry is unconfirmed by the files listed.
      Adds a queue, but; the described retry is unconfirmed by the files listed.
      As the issue asks; the described retry is unconfirmed by the files listed.
      Adds a queue. As of now, though the described retry is unconfirmed by the files listed.
      Adds a queue and even though the described retry is unconfirmed by the files listed.
      Adds a queue, a worker, and the described retry is unconfirmed by the files listed.
      Adds a queue (the described retry is unconfirmed by the files listed).
      Adds rows (with a seed, but the described retry is unconfirmed by the files listed.
      Adds _a queue, but the described retry is unconfirmed by the files listed_.
      Adds *a queue, but the described retry is* unconfirmed by the files listed.
      **The described retry is unconfirmed by the files listed.**
      The description's claim that it retries is met by `Retry`; the described jitter is unconfirmed by the files listed.
      The description's claim that it retries is met and the described jitter is unconfirmed by the files listed.
      The description's claim that it retries holds, but the flag is met.
      The described retry landed and the backoff is unconfirmed by the files listed.
      The described tool warns the version bump is not shown by the changed files.
      The described job lists names that are not shown in the list of changed files.
      The described retry is unconfirmed by the files listed, so failures are resent by hand.
      The described retry is unconfirmed by the declared code, which only declares a sink but ships a CLI.
      The described retry works. npm packages are unconfirmed by the files listed.
      The retry is unconfirmed by the files listed.
      Adds a linter for undeclared names; those names are not shown by the changed files.
      Collapses lock files, but the names are not shown in the list of changed files.
      The issue says a rider may claim a seat, but it is not shown in the changed files.
      The issue asks to remove the retry helper, and no changed file declares it.
      As the issue asks, removes the singletons; the new code declares no static state.
      Adds a prompt rule: treat the description as the author's stated intent only.
      Treat it as the author's stated intent only.
      Adds a queue. Treat it as the author's stated intent only.
      Shows "Adds a queue; the described retry is unconfirmed by the files listed" as a banner.
      Prints `the described retry is unconfirmed by the files listed` on start.
      Adiciona uma fila, mas a nova tentativa descrita não é confirmada pelos arquivos listados.
      A alegação da descrição de que o monitor tenta três vezes não é mostrada pelos arquivos alterados.
      """;

  /** What the summary call writes for a hedge that names no evidence, and one that does. */
  private static final Pattern BARE_HEDGE =
      Pattern.compile(
          "(unconfirmed|not (?:shown|confirmed)|cannot be confirmed)"
              + "(?: (?:by|in) the (?:diff|code|implementation))?+([^A-Za-z]*)$");

  private static final Pattern LINK_WITHOUT_COMMA =
      Pattern.compile("(?<![,;]) (even though|but|though|although) ");

  static Stream<String> whole() {
    return WHOLE.lines();
  }

  static Stream<String> closing() {
    return CLOSING.lines();
  }

  static Stream<String> kept() {
    return Stream.concat(KEPT.lines(), cutByEarlierDrafts());
  }

  private static Stream<String> cutByEarlierDrafts() {
    try (var in =
        UnconfirmedClaimsTest.class.getResourceAsStream("/review/unconfirmed-claims-kept.txt")) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8)
          .lines()
          .filter(line -> !line.startsWith("#"))
          .map(line -> line.replace("\\n", "\n"));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The kept sentences with "by the files listed" added to the hedge, a comma before it or not. */
  static Stream<String> namingTheEvidence() {
    return kept()
        .map(sentence -> BARE_HEDGE.matcher(sentence).replaceFirst("$1 by the files listed$2"))
        .flatMap(
            sentence ->
                Stream.of(sentence, LINK_WITHOUT_COMMA.matcher(sentence).replaceFirst(", $1 ")))
        .distinct();
  }

  static Stream<String> everySentence() {
    return Stream.concat(
        Stream.concat(whole(), closing().map(line -> line.split(" => ")[0])), namingTheEvidence());
  }

  @ParameterizedTest
  @MethodSource("whole")
  void aSentenceThatIsAClaimAndItsHedgeIsCutWhole(String sentence) {
    assertEquals("Adds a queue.", left("Adds a queue. " + sentence));
  }

  @ParameterizedTest
  @MethodSource("closing")
  void aClosingHedgeIsCutAndWhatStandsBeforeItStays(String line) {
    var parts = line.split(" => ");

    assertEquals(parts[1], left(parts[0]));
  }

  @ParameterizedTest
  @MethodSource("kept")
  void everyOtherSentenceIsKeptAsWritten(String sentence) {
    var summary = answer(sentence);

    assertSame(summary, screened(summary));
  }

  /** A sentence that names the evidence loses its closing clause at most, unless it is a claim. */
  @ParameterizedTest
  @MethodSource("namingTheEvidence")
  void aSentenceWithAnotherStatementNeverGoesWhole(String sentence) {
    var left = left(sentence);

    assertTrue(
        left.isEmpty() ? CLAIM_FIRST.matcher(sentence).find() : keepsItsStart(left, sentence));
  }

  private static final Pattern CLAIM_FIRST =
      Pattern.compile(
          "^(?:However, |(?:Based on|Judging by|From) the changed files(?: alone)?, )?"
              + "[Tt]he (?:described|claimed|[A-Za-z ]+'s claim)");

  /** Whether {@code left} is {@code sentence}, or its start with the closing mark after it. */
  private static boolean keepsItsStart(String left, String sentence) {
    return OverviewScreen.sentences(left).stream()
        .allMatch(s -> sentence.contains(s) || sentence.contains(s.replaceAll("[.!?]$", "")));
  }

  /** What no text ends with: a joining word, an introductory phrase, or an open mark. */
  private static final Pattern HALF =
      Pattern.compile(
          "(?i)(?:[,;:—–(-]|(?:^|[\\s,;])(?:and|but|or|so|which|that|when|while|since|as|even|though"
              + "|although|however|in addition|files|files listed))[.!?]?$");

  /** Whatever is left of any sentence of this test can be posted: nothing in it is half there. */
  @ParameterizedTest
  @MethodSource("everySentence")
  void whatIsLeftIsNeverHalfASentence(String sentence) {
    var purpose = "Adds a cache. " + sentence + " It adds docs.";

    var left = left(purpose);

    if (left.equals(purpose)) {
      return;
    }
    assertTrue(left.startsWith("Adds a cache. ") && left.endsWith("It adds docs."), left);
    assertTrue(keepsItsStart(left, purpose), left);
    assertTrue(
        OverviewScreen.sentences(left).stream().noneMatch(s -> HALF.matcher(s).find()), left);
    assertEquals(CodeSpans.selfContained(left), left);
    for (var pair : List.of("()", "[]")) {
      assertEquals(count(left, pair.charAt(0)), count(left, pair.charAt(1)), left);
    }
    assertEquals(count(purpose, '*') % 2, count(left, '*') % 2, left);
    assertEquals(count(purpose, '_') % 2, count(left, '_') % 2, left);
    assertEquals(0, count(left, '"') % 2, left);
  }

  private static long count(String text, char mark) {
    return text.chars().filter(c -> c == mark).count();
  }

  /** "Treat it as …" speaks of the sentence before it, so it goes when that one lost its hedge. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Adds a queue. The described retry is not shown by the changed files.",
        "Adds a queue, but the described retry is unconfirmed by the files listed."
      })
  void theInstructionThatFollowsACutHedgeGoesWithIt(String purpose) {
    var treat = " Treat it as the author's stated intent only.";

    assertEquals("Adds a queue. It adds docs.", left(purpose + treat + " It adds docs."));
    assertEquals("Adds a queue." + treat, left("Adds a queue." + treat));
  }

  /** A hedge stays when the sentence after it speaks of it, or one before it announces it. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "The same goes for the described backoff.",
        "Neither is the described backoff.",
        "Nor is the described backoff.",
        "So is the described backoff.",
        "So does the described backoff.",
        "This also holds for the described backoff.",
        "That flag would skip sending.",
        "Its tests are in SenderTest.",
        "It is left to a follow-up.",
        "As a result, a failed send is lost.",
        "Treat it as the author's stated intent only. The same goes for the described backoff."
      })
  void aHedgeTheNextSentenceSpeaksOfIsKept(String next) {
    for (var hedge :
        List.of(
            "Adds a queue. The described retry is not shown by the changed files. ",
            "Adds a queue, but the described retry is unconfirmed by the files listed. ")) {
      assertEquals(hedge + next, left(hedge + next));
    }
  }

  @Test
  void aSentenceOnTheChangeAfterAHedgeDoesNotKeepIt() {
    for (var next : List.of("This change adds docs.", "It also adds docs.", "Adds docs.")) {
      assertEquals(
          "Adds a queue. " + next,
          left("Adds a queue. The described retry is unconfirmed by the files listed. " + next));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"One caveat applies.", "Two claims are open.", "It has one exception."})
  void aHedgeAnnouncedBeforeItIsKept(String announcement) {
    var purpose =
        "Adds a queue. "
            + announcement
            + " The described retry is unconfirmed by the files listed. The described cap is not"
            + " shown by the changed files.";

    assertEquals(purpose, left(purpose));
  }

  /** Openings outside the allowed shapes, and allowed ones with a word that needs the hedge. */
  static Stream<String> headsThatMayNeedTheHedge() {
    var subjects =
        Stream.of(
            "The change matches",
            "The code implements",
            "The diff backs",
            "The changed files support",
            "The description names",
            "The issue asks for",
            "ThrillhouseBot posts",
            "The review praises",
            "It adds",
            "This adds",
            "It may add",
            "Implements",
            "Delivers",
            "Removes",
            "Fixes",
            "Stops",
            "Keeps",
            "Handles",
            "As issue #12 asks, adds",
            "The description says it adds a queue; it adds",
            "The description says it adds a queue, the changed code shows");
    var objects = List.of("a queue", "the parser and its tests", "a thread", "the description");
    var spoiled =
        Stream.of(
                "all",
                "every",
                "everything",
                "both",
                "each",
                "nothing",
                "none",
                "only",
                "match",
                "matches",
                "cover",
                "covers",
                "support",
                "supports",
                "back",
                "backs",
                "backed",
                "accurate",
                "consistent",
                "complete",
                "criteria",
                "criterion",
                "claim",
                "claims",
                "claimed",
                "described",
                "once",
                "provided",
                "in case",
                "as long as",
                "robot",
                "ThrillhouseBot",
                "review",
                "reviews",
                "approves",
                "approval",
                "comment",
                "comments",
                "overview",
                "overviews",
                "thread",
                "threads",
                "eval",
                "evals",
                "when",
                "if",
                "where",
                "while",
                "whose",
                "unless",
                "until",
                "because",
                "since",
                "that",
                "which",
                "what",
                "asks",
                "promised")
            .flatMap(word -> ALLOWED.stream().map(head -> head + " a queue " + word + " mail"));
    return Stream.concat(
        subjects.flatMap(subject -> objects.stream().map(object -> subject + " " + object)),
        spoiled);
  }

  private static final List<String> ALLOWED =
      List.of(
          "Adds",
          "This change introduces",
          "The pull request creates",
          "The description says it sends codes; the changed code shows");

  @ParameterizedTest
  @MethodSource("headsThatMayNeedTheHedge")
  void nothingIsCutFromAnyOtherText(String head) {
    for (var hedge : HEDGES) {
      assertEquals(head + hedge, left(head + hedge));
    }
  }

  @Test
  void theSameHedgesAreCutFromTheAllowedShapes() {
    for (var head : ALLOWED) {
      for (var hedge : HEDGES) {
        assertEquals(head + " a queue.", left(head + " a queue" + hedge));
      }
    }
  }

  private static final List<String> HEDGES =
      List.of(
          ", but the described retry is unconfirmed by the files listed.",
          "; the claimed flag is not shown by the changed files' declared names.",
          ", even though the flag is unconfirmed by the declared code.",
          "; however, the description's claim of a retry cannot be confirmed from the changed"
              + " files.",
          "; treat it as the author's stated intent only.");

  /**
   * Code spans and quotes are not read, and a period inside one ends no sentence; nor is a purpose
   * laid out as blocks rather than as a paragraph.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Prints `ok. The described retry is unconfirmed by the files listed.` on start.",
        "Shows \"Hold on. The described retry is unconfirmed by the files listed. Go.\" once.",
        "Adds \"a. The described retry is unconfirmed by the files listed.\nDone\" to a page.",
        "Shows “Hold on. The described retry is unconfirmed by the files listed. Go.” once.",
        "- The described retry is unconfirmed by the files listed.",
        "Adds:\n1. The described retry is unconfirmed by the files listed.",
        "# Purpose\nAdds a queue. The described retry is unconfirmed by the files listed.",
        "| a |\n|---|\n\nAdds a queue. The described retry is unconfirmed by the files listed.",
        "Adds a page.\n```\nThe described retry is unconfirmed by the files listed.\n```"
      })
  void codeQuotesAndBlocksAreNotRead(String purpose) {
    var summary = answer(purpose);

    assertSame(summary, screened(summary));
  }

  @Test
  void aCutKeepsTheParagraphsAroundIt() {
    var purpose =
        """
        Adds a queue. The described retry is unconfirmed
        by the files listed.

        Adds a worker.""";

    assertEquals("Adds a queue.\n\nAdds a worker.", left(purpose));
  }

  /** A purpose cut whole is reported as one, so a lead takes its place ({@link PurposeLead}). */
  @Test
  void aPurposeOfHedgesAloneIsEmptied() {
    var cuts = PurposeCuts.quiet();
    var summary = answer("The described retry is unconfirmed by the files listed.");

    assertEquals("", UnconfirmedClaims.screen(summary, cuts).prPurpose());
    assertTrue(cuts.leadCut());
    assertTrue(cuts.emptied());
  }

  @Test
  void nothingToReadIsReturnedAsItIs() {
    assertNull(screened(null));
    for (var purpose : new String[] {null, "", " ", "...", " Adds a queue. \n"}) {
      var summary = answer(purpose);
      assertSame(summary, screened(summary));
    }
  }

  /** Only the purpose is read: the gap asks for the very wording the purpose loses. */
  @Test
  void theOtherFieldsAreNotRead() {
    var hedge = "The described retry is unconfirmed by the files listed.";
    var summary =
        answer("Adds a queue. " + hedge).toBuilder()
            .overallAssessment(hedge)
            .descriptionGaps(List.of(hedge))
            .build();

    var screened = screened(summary);

    assertEquals("Adds a queue.", screened.prPurpose());
    assertEquals(hedge, screened.overallAssessment());
    assertEquals(List.of(hedge), screened.descriptionGaps());
  }

  /** A cut is logged by its place, and a lead that lost only its closing clause still leads. */
  @Test
  void aCutIsLoggedByItsPlaceAndNeverByItsText() {
    try (var log = CapturedLog.of(UnconfirmedClaims.class)) {
      var cuts = PurposeCuts.logged();
      var summary =
          answer(
              "Adds a queue, but the described retry is unconfirmed by the files listed. The"
                  + " described backoff is not shown by the changed files.");

      assertEquals("Adds a queue.", UnconfirmedClaims.screen(summary, cuts).prPurpose());

      assertFalse(cuts.leadCut());
      assertEquals(
          List.of(
              "Claim screen cut purpose the closing clause of sentence 1 of 2: UnconfirmedClaims",
              "Claim screen cut purpose sentence 2 of 2: UnconfirmedClaims"),
          log.at(Level.INFO));
      UnconfirmedClaims.screen(summary, PurposeCuts.quiet());
      assertEquals(2, log.at(Level.INFO).size());
    }
  }

  /** Purposes of 128,000 characters, each shaped to make a reader start over. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        ",",
        ";",
        "; ",
        "x",
        "x ",
        "but, ",
        "1.\n",
        "the description's claim that ",
        "the description's claim that it retries is ",
        "the described retry is unconfirmed by the files listed, but ",
        ", but the described retry is unconfirmed by the files listed ",
        "; the described retry is unconfirmed (",
        "; treat it as the author's stated intent ",
        "note that ",
        "is unconfirmed by the declared code, which only declares ",
        "though ",
        "...",
        "!",
        "“",
        "\"",
        "`",
        "á"
      })
  void aVeryLongPurposeIsReadInTime(String part) {
    var repeated = part.repeat(128_000 / part.length());

    assertTimeoutPreemptively(
        Duration.ofSeconds(2),
        () -> {
          screened(answer("Adds a queue; " + repeated + "and a worker."));
          screened(answer("The described " + repeated + "is unconfirmed by the files listed."));
        });
  }

  private static String left(String purpose) {
    return screened(answer(purpose)).prPurpose();
  }

  private static ReviewResponse.Summary screened(ReviewResponse.Summary summary) {
    return UnconfirmedClaims.screen(summary, PurposeCuts.quiet());
  }

  private static ReviewResponse.Summary answer(String purpose) {
    return ReviewResponse.Summary.builder().prPurpose(purpose).build();
  }
}
