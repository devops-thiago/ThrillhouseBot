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
package dev.thiagogonzaga.thrillhousebot.review.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** #1080: the verifier's judgment of a kept finding's suggestion and side claims, applied. */
class FindingRevisionsTest {

  /** scala ThrillhouseBot-test#248: the suggested loop never runs. */
  private static final String BROKEN_LOOP =
      """
        def transferBags(flight: String): Seq[ManifestBag] = {
          val builder = scala.collection.mutable.ListBuffer.empty[ManifestBag]
          var cursor: Option[String] = None
          while (cursor.isDefined) {
            val page = api.fetchPage(flight, cursor)
            builder ++= page.bags
            cursor = page.nextCursor
          }
          builder.toSeq
        }""";

  private static final String FIXED_LOOP =
      """
        def transferBags(flight: String): Seq[ManifestBag] = {
          val builder = scala.collection.mutable.ListBuffer.empty[ManifestBag]
          var page = api.fetchPage(flight, None)
          builder ++= page.bags
          while (page.nextCursor.isDefined) {
            page = api.fetchPage(flight, page.nextCursor)
            builder ++= page.bags
          }
          builder.toSeq
        }""";

  private static final String OLD =
      """
        def transferBags(flight: String): Seq[ManifestBag] =
          api.fetchPage(flight, None).bags""";

  private static ReviewResponse.Finding finding(String description, String suggestionNew) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("high")
        .file("scala/src/main/scala/baggage/ManifestClient.scala")
        .line(47)
        .title("transferBags reads only the first manifest page")
        .description(description)
        .suggestionOld(OLD)
        .suggestionNew(suggestionNew)
        .build();
  }

  private static VerificationResponse.Verdict verdict(
      String suggestion, String suggestionNew, List<String> cut) {
    return new VerificationResponse.Verdict(
        1,
        null,
        "confirmed",
        "high",
        "high",
        "the loop never runs",
        suggestion,
        suggestionNew,
        cut);
  }

  @Test
  void replaceSwapsInTheCorrectedCodeAndKeepsTheLinesItReplaces() {
    var raised = finding("Only page one is read.", BROKEN_LOOP);

    var revised = FindingRevisions.revised(raised, verdict("replace", FIXED_LOOP, List.of()));

    assertEquals(FIXED_LOOP, revised.suggestionNew());
    assertEquals(OLD, revised.suggestionOld());
    assertEquals(raised.title(), revised.title());
    assertEquals(raised.risk(), revised.risk());
    assertEquals(raised.description(), revised.description());
  }

  @Test
  void dropRemovesTheSuggestionAndKeepsTheFinding() {
    var raised = finding("Only page one is read.", BROKEN_LOOP);

    var revised = FindingRevisions.revised(raised, verdict(" Drop ", null, List.of()));

    assertNull(revised.suggestionNew());
    assertEquals(OLD, revised.suggestionOld(), "the anchor the suggestion quoted stays");
    assertEquals(raised.description(), revised.description());
    assertEquals(raised.line(), revised.line());
  }

  @Test
  void aContradictedSentenceIsCut() {
    // zig ThrillhouseBot-test#250: a passing fixture said to break after the fix.
    var raised =
        finding(
            "The slice stops one digit short. Note that fixing the slice also makes the fixture"
                + " LS000123408 fail. Any real barcode is misclassified.",
            BROKEN_LOOP);

    var revised =
        FindingRevisions.revised(
            raised,
            verdict(
                null,
                null,
                List.of(" Note that fixing the slice also makes the fixture LS000123408 fail. ")));

    assertEquals(
        "The slice stops one digit short. Any real barcode is misclassified.",
        revised.description());
    assertEquals(BROKEN_LOOP, revised.suggestionNew());
  }

  @Test
  void theFirstOrLastSentenceIsCutAndLineBreaksStay() {
    var raised =
        finding(
            """
            An invented first claim is here. The defect.
            A second line.
            An invented last claim stands here.\
            """,
            null);

    var revised =
        FindingRevisions.revised(
            raised,
            verdict(
                null,
                null,
                List.of(
                    "An invented first claim is here.", "An invented last claim stands here.")));

    assertEquals("The defect.\nA second line.\n", revised.description());
    assertEquals(
        "Ends a line.\nNext line.",
        FindingRevisions.withoutSentence(
            raised, "Ends a line. Cut this sentence.\nNext line.", "Cut this sentence."));
    assertEquals(
        "Ends a line.\r\nNext line.",
        FindingRevisions.withoutSentence(
            raised, "Ends a line. Cut this sentence.\r\nNext line.", "Cut this sentence."));
  }

  @Test
  void aSuggestionAndACutApplyTogether() {
    var raised = finding("Only page one is read. The constant MAX_PAGES is misspelt.", BROKEN_LOOP);

    var revised =
        FindingRevisions.revised(
            raised, verdict("replace", FIXED_LOOP, List.of("The constant MAX_PAGES is misspelt.")));

    assertEquals(FIXED_LOOP, revised.suggestionNew());
    assertEquals("Only page one is read.", revised.description());
  }

  @Test
  void nothingChangesWithoutAVerdictOrWithNothingToApply() {
    var raised = finding("Only page one is read.", BROKEN_LOOP);

    assertSame(raised, FindingRevisions.revised(raised, null));
    assertSame(raised, FindingRevisions.revised(raised, verdict(null, null, null)));
    assertSame(raised, FindingRevisions.revised(raised, verdict("keep", FIXED_LOOP, List.of())));
  }

  @ParameterizedTest
  @ValueSource(strings = {"rewrite", "", "  "})
  void anUnknownSuggestionLabelKeepsTheSuggestion(String label) {
    var raised = finding("Only page one is read.", BROKEN_LOOP);

    assertSame(raised, FindingRevisions.revised(raised, verdict(label, FIXED_LOOP, List.of())));
  }

  @Test
  void aReplaceWithNoNewOrTheSameCodeKeepsTheSuggestion() {
    var raised = finding("Only page one is read.", BROKEN_LOOP);

    assertSame(raised, FindingRevisions.revised(raised, verdict("replace", null, List.of())));
    assertSame(raised, FindingRevisions.revised(raised, verdict("replace", " \n", List.of())));
    assertSame(
        raised, FindingRevisions.revised(raised, verdict("replace", BROKEN_LOOP, List.of())));
  }

  @Test
  void aFindingWithNoSuggestionGetsNone() {
    for (var none : Arrays.asList(null, " ")) {
      var raised = finding("Only page one is read.", none);

      assertSame(raised, FindingRevisions.revised(raised, verdict("replace", FIXED_LOOP, null)));
      assertSame(raised, FindingRevisions.revised(raised, verdict("drop", null, null)));
    }
  }

  @Test
  void aCutTheDescriptionDoesNotHoldWholeChangesNothing() {
    var raised = finding("Only page one is read. Every bag on page two is lost.", null);

    for (var cut :
        List.of(
            "A sentence the description does not have.",
            "page two is lost.",
            "Every bag on page two",
            "is read.",
            "Short.")) {
      assertSame(raised, FindingRevisions.revised(raised, verdict(null, null, List.of(cut))), cut);
    }
  }

  @Test
  void aSentenceRunOnToTheOneBeforeIsNotCut() {
    var raised = finding("x", null);
    var description = "The loop is never entered.Every bag on page two is lost.";

    assertSame(
        description,
        FindingRevisions.withoutSentence(raised, description, "Every bag on page two is lost."));
  }

  /**
   * rc15 review of #1170: a period that closes an abbreviation, sits inside a decimal or joins a
   * dotted name ends no sentence, so a cut bounded by one is a fragment and is not made.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "Use a guard, e.g. a null check before the loop. The loop never runs.|a null check before"
            + " the loop.",
        "Use a guard, e.g. a null check before the loop. The loop never runs.|Use a guard, e.g.",
        "Pick a fixture, i.e. the second one in the file. The loop never runs.|the second one in"
            + " the file.",
        "It reads tags, ids, etc. and stores them all. The loop never runs.|and stores them all.",
        "Compare page one vs. the last page of the run. The loop never runs.|the last page of the"
            + " run.",
        "See the old loop, cf. the new one in the change. The loop never runs.|the new one in the"
            + " change.",
        "The ratio here is 1.5 times the page size. The loop never runs.|The ratio here is 1.",
        "The ratio here is 1.5 times the page size. The loop never runs.|5 times the page size.",
        "It calls Foo.bar on every page it reads. The loop never runs.|It calls Foo.",
        "It calls Foo.bar on every page it reads. The loop never runs.|bar on every page it"
            + " reads.",
        "The test in Client.java covers this case. The loop never runs.|The test in Client.",
        "The parser rejects Dr. Smith's valid input by mistake. The loop never runs.|Smith's valid"
            + " input by mistake.",
        "The parser rejects Dr. Smith's valid input by mistake. The loop never runs.|The parser"
            + " rejects Dr.",
        "The fixture Mr. Jones wrote reads one page. The loop never runs.|Jones wrote reads one"
            + " page.",
        "It cites Prof. Knuth on the sort it uses. The loop never runs.|Knuth on the sort it"
            + " uses.",
        "Ask Mrs. Lee or Ms. Kay about the old loop. The loop never runs.|Kay about the old loop.",
      })
  void aPeriodThatEndsNoSentenceBoundsNoCut(String description, String cut) {
    var raised = finding(description, null);

    assertSame(description, FindingRevisions.withoutSentence(raised, description, cut));
  }

  @Test
  void aWholeSentenceHoldingAbbreviationsDecimalsAndDottedNamesIsCut() {
    var raised = finding("x", null);

    assertEquals(
        "The loop never runs. It returns no bags.",
        FindingRevisions.withoutSentence(
            raised,
            "The loop never runs. It calls Foo.bar 1.5 times, e.g. in Client.java. It returns no"
                + " bags.",
            "It calls Foo.bar 1.5 times, e.g. in Client.java."));
  }

  /**
   * #1178: only a capitalised title closes an abbreviation, so a sentence ending in a unit ("500
   * ms.") or a word that ends in the same letters ("CIDR.") still bounds a cut.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "The timeout is 500 ms. Every bag on page two is lost. The loop never runs.|The timeout is"
            + " 500 ms. The loop never runs.",
        "It parses the CIDR. Every bag on page two is lost. The loop never runs.|It parses the"
            + " CIDR. The loop never runs.",
        "Dr. Smith wrote the parser. Every bag on page two is lost. The loop never runs.|Dr. Smith"
            + " wrote the parser. The loop never runs.",
      })
  void aWholeSentenceNextToAWordThatIsNoTitleIsCut(String description, String revised) {
    var raised = finding(description, null);

    assertEquals(
        revised,
        FindingRevisions.withoutSentence(raised, description, "Every bag on page two is lost."));
  }

  @Test
  void theLastSentenceLeftIsNeverCut() {
    var raised = finding("Only page one is read. Every bag on page two is lost.", null);

    var revised =
        FindingRevisions.revised(
            raised,
            verdict(
                null, null, List.of("Only page one is read.", "Every bag on page two is lost.")));

    assertEquals("Every bag on page two is lost.", revised.description());
    assertSame(
        raised,
        FindingRevisions.revised(
            raised,
            verdict(null, null, List.of("Only page one is read. Every bag on page two is lost."))));
  }

  @Test
  void aFindingWithNoDescriptionIsLeftAlone() {
    var raised = finding(null, null);

    assertSame(
        raised,
        FindingRevisions.revised(raised, verdict(null, null, List.of("A long enough sentence."))));
  }

  @Test
  void aCutEndingInAQuestionOrExclamationMarkIsWholeSentences() {
    var raised = finding("Is the loop ever run? It never runs at all! The page is lost.", null);

    var revised =
        FindingRevisions.revised(
            raised, verdict(null, null, List.of("Is the loop ever run?", "It never runs at all!")));

    assertEquals("The page is lost.", revised.description());
  }

  /**
   * #1667: a cut that starts or ends inside a code span is no whole sentence: taking it would leave
   * half the span to pair with a later one, so the description stays as it is.
   */
  @Test
  void aCutThatStartsOrEndsInsideACodeSpanIsRefused() {
    var description = "Calls `retry. Then` backoff on reads. It reads `Client` twice.";
    var raised = finding(description, null);

    assertSame(
        description,
        FindingRevisions.withoutSentence(raised, description, "Then` backoff on reads."));
    assertSame(description, FindingRevisions.withoutSentence(raised, description, "Calls `retry."));
    assertEquals(
        "It reads `Client` twice.",
        FindingRevisions.withoutSentence(
            raised, description, "Calls `retry. Then` backoff on reads."));
  }
}
