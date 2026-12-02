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
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.spy;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The one fold of a round's findings over the earlier open ones, and what blocks among them. */
class WeighedFindingsTest {

  private static Finding finding(RiskLevel risk, Confidence confidence, String description) {
    return new Finding(risk, confidence, "src/A.java", 7, "Overflow", description, "old", "new");
  }

  private static List<Finding> grades(String description) {
    var all = new ArrayList<Finding>();
    for (var risk : RiskLevel.values()) {
      for (var confidence : Confidence.values()) {
        all.add(finding(risk, confidence, description));
      }
    }
    return all;
  }

  // The rule the fold rests on: whatever the two grades and the mode, the one entry blocks exactly
  // when one of its copies does, and it is shown at the grade of one of them.
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void aFindingRaisedAgainBlocksWhenEitherCopyDoesAndIsShownAtOneCopysGrade(
      BlockingStrictness mode) {
    for (var earlier : grades("as first raised")) {
      for (var raised : grades("as raised again")) {
        var open = WeighedFindings.of(List.of(raised), List.of(earlier), mode);

        var label = mode + ": " + earlier + " then " + raised;
        assertEquals(1, open.listed().size(), label);
        var shown = open.listed().get(0);
        assertEquals("as raised again", shown.description(), label);
        assertTrue(open.carried().contains(shown), label);
        var either = mode.isBlocking(earlier) || mode.isBlocking(raised);
        assertEquals(either, mode.isBlocking(shown), label);
        assertEquals(either ? List.of(shown) : List.of(), open.blocking(), label);
        assertEquals(either, open.blocks(raised), label);
        var expected = shownFirst(mode, earlier, raised) ? earlier : raised;
        assertEquals(expected.risk(), shown.risk(), label);
        assertEquals(expected.confidence(), shown.confidence(), label);
      }
    }
  }

  /** What blocks, written out here: mode/severity/confidence. */
  private static final Set<String> BLOCKS =
      Set.of(
          "STRICT/CRITICAL/HIGH",
          "STRICT/CRITICAL/MEDIUM",
          "STRICT/CRITICAL/LOW",
          "STRICT/HIGH/HIGH",
          "STRICT/HIGH/MEDIUM",
          "STRICT/HIGH/LOW",
          "BALANCED/CRITICAL/HIGH",
          "BALANCED/HIGH/HIGH",
          "LENIENT/CRITICAL/HIGH");

  /** The grades that get no thread, written out here: a medium or low finding at low confidence. */
  private static final Set<String> NO_THREAD = Set.of("MEDIUM/LOW", "LOW/LOW");

  /**
   * The order a grade is shown by, written out here: one that blocks under the mode first, then one
   * that has a thread, then the more severe, then the more confident. Lower comes first.
   */
  private static int rank(BlockingStrictness mode, Finding f) {
    var grade = f.risk() + "/" + f.confidence();
    var blocks = BLOCKS.contains(mode + "/" + grade) ? 0 : 1;
    var threaded = NO_THREAD.contains(grade) ? 1 : 0;
    var severity = List.of("CRITICAL", "HIGH", "MEDIUM", "LOW").indexOf(f.risk().name());
    var confidence = List.of("HIGH", "MEDIUM", "LOW").indexOf(f.confidence().name());
    return ((blocks * 2 + threaded) * 4 + severity) * 3 + confidence;
  }

  /** Whether the earlier copy's grade is shown: only when it ranks strictly before this round's. */
  private static boolean shownFirst(BlockingStrictness mode, Finding earlier, Finding raised) {
    return rank(mode, earlier) < rank(mode, raised);
  }

  // A critical finding still open is not hidden behind a high copy that does not block either.
  @Test
  void whenNeitherCopyBlocksTheMoreSevereOneIsShown() {
    var earlier = finding(RiskLevel.CRITICAL, Confidence.MEDIUM, "old");
    var raised = finding(RiskLevel.HIGH, Confidence.HIGH, "new");

    var lenient = WeighedFindings.of(List.of(raised), List.of(earlier), BlockingStrictness.LENIENT);
    var balanced =
        WeighedFindings.of(List.of(raised), List.of(earlier), BlockingStrictness.BALANCED);

    assertEquals(RiskLevel.CRITICAL, lenient.listed().get(0).risk());
    assertEquals(Confidence.MEDIUM, lenient.listed().get(0).confidence());
    assertEquals(lenient.listed(), lenient.withheldByConfidence());
    assertEquals(List.of(), lenient.blocking());
    assertSame(raised, balanced.listed().get(0));
    assertEquals(List.of(raised), balanced.blocking());
  }

  // A double-check item raised again at a grade that gets a thread has one: it is listed at that
  // grade, so no surface takes it for an item with no thread.
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void anEntryWithACopyThatGetsAThreadIsListedAsHavingOne(BlockingStrictness mode) {
    var doubleCheck = finding(RiskLevel.MEDIUM, Confidence.LOW, "old");
    var threaded = finding(RiskLevel.LOW, Confidence.HIGH, "new");

    var promoted = WeighedFindings.of(List.of(threaded), List.of(doubleCheck), mode);
    var demoted = WeighedFindings.of(List.of(doubleCheck), List.of(threaded), mode);

    assertTrue(promoted.listed().get(0).postsInline());
    assertTrue(demoted.listed().get(0).postsInline());
    assertEquals("old", demoted.listed().get(0).description());
  }

  // A listing of findings this round could not post holds the raised copy of a blocker: it is not
  // folded away as "not blocking", though that copy's own grade does not block.
  @Test
  void theRaisedCopyOfABlockerCountsAsBlockingWhereverItIsListed() {
    var earlier = finding(RiskLevel.HIGH, Confidence.HIGH, "old");
    var raised = finding(RiskLevel.HIGH, Confidence.MEDIUM, "new");
    var unrelated = new Finding(RiskLevel.LOW, "src/C.java", 1, "Other", "d", null, null);
    var open =
        WeighedFindings.of(
            List.of(raised, unrelated), List.of(earlier), BlockingStrictness.BALANCED);

    assertTrue(open.blocks(raised));
    assertEquals(
        "listing", VerdictDigest.foldUnlessBlocking("listing", List.of(raised, unrelated), open));
    assertTrue(
        VerdictDigest.foldUnlessBlocking("listing", List.of(unrelated), open)
            .contains("Not blocking: 1 finding"));
  }

  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void everyCriticalOrHighFindingEitherBlocksOrIsCountedAsNotBlocking(BlockingStrictness mode) {
    var raised = new ArrayList<Finding>();
    var line = 0;
    for (var grade : grades("d")) {
      raised.add(
          new Finding(
              grade.risk(), grade.confidence(), "src/B.java", ++line, "T" + line, "d", null, null));
    }

    var open = WeighedFindings.of(raised, List.of(), mode);

    var severe =
        raised.stream()
            .filter(f -> f.risk() == RiskLevel.CRITICAL || f.risk() == RiskLevel.HIGH)
            .count();
    assertEquals(severe, open.blocking().size() + open.notBlocking().size());
    assertTrue(open.notBlocking().containsAll(open.withheldByConfidence()));
    assertTrue(open.blocking().stream().noneMatch(open.notBlocking()::contains));
    assertEquals(
        open.blocking().isEmpty(),
        ReviewState.fromFindings(raised, mode) != ReviewState.REQUEST_CHANGES);
  }

  @Test
  void theRaisedCopyIsKeptAsItIsWhenItsGradeIsShown() {
    var earlier = finding(RiskLevel.HIGH, Confidence.MEDIUM, "old");
    var raised = finding(RiskLevel.HIGH, Confidence.HIGH, "new");

    var open = WeighedFindings.of(List.of(raised), List.of(earlier), BlockingStrictness.BALANCED);

    assertSame(raised, open.listed().get(0));
  }

  // #969: an open entry equal to one of the round's findings is that finding, title or no title.
  @Test
  void anEqualRecordIsFoldedEvenWithoutATitle() {
    var untitled = new Finding(RiskLevel.HIGH, "src/A.java", 7, null, "d", null, null);
    var copy = new Finding(RiskLevel.HIGH, "src/A.java", 7, null, "d", null, null);
    var otherText = new Finding(RiskLevel.HIGH, "src/A.java", 7, null, "another", null, null);

    assertEquals(
        1,
        WeighedFindings.of(List.of(untitled), List.of(copy), BlockingStrictness.BALANCED)
            .listed()
            .size());
    assertEquals(
        2,
        WeighedFindings.of(List.of(untitled), List.of(otherText), BlockingStrictness.BALANCED)
            .listed()
            .size());
  }

  // #934: nothing still open is dropped for resembling another.
  @Test
  void eachRoundFindingAbsorbsAtMostOneEarlierOne() {
    var raised = finding(RiskLevel.HIGH, Confidence.HIGH, "now");
    var first = finding(RiskLevel.HIGH, Confidence.HIGH, "first");
    var second = finding(RiskLevel.HIGH, Confidence.HIGH, "second");
    var elsewhere = new Finding(RiskLevel.LOW, "src/C.java", 1, "Other", "d", null, null);

    var open =
        WeighedFindings.of(
            List.of(raised), List.of(first, second, elsewhere), BlockingStrictness.BALANCED);

    assertEquals(List.of(raised, second, elsewhere), open.listed());
    assertEquals(3, open.carried().size());
    assertEquals(List.of(raised, second), open.blocking());
    assertFalse(open.blocks(elsewhere));
  }

  @Test
  void blockingComesMostSevereFirst() {
    var high = new Finding(RiskLevel.HIGH, "src/A.java", 1, "H", "d", null, null);
    var critical = new Finding(RiskLevel.CRITICAL, "src/A.java", 2, "C", "d", null, null);

    var open = WeighedFindings.of(List.of(high), List.of(critical), BlockingStrictness.BALANCED);

    assertEquals(List.of(critical, high), open.blocking());
  }

  /**
   * The fold and the question whether a listing blocks look each finding up only among those with
   * its line and title: a finding of the round is read as often next to fifty earlier open findings
   * as next to one. Walking the whole other list for each finding read it once per finding there.
   */
  @Test
  void foldingAndAskingWhetherAListingBlocksReadEachFindingOnce() {
    assertEquals(lineReadsNextTo(1), lineReadsNextTo(50));
  }

  /** How often a blocking finding of the round has its line read, next to {@code others}. */
  private static long lineReadsNextTo(int others) {
    var raised =
        spy(
            new Finding(
                RiskLevel.CRITICAL, Confidence.HIGH, "src/A.java", 7, "Overflow", "d", null, null));
    var earlier = new ArrayList<Finding>();
    for (var i = 0; i < others; i++) {
      earlier.add(
          new Finding(
              RiskLevel.LOW, Confidence.LOW, "src/B.java", 100 + i, "Open " + i, "d", null, null));
    }

    var open = WeighedFindings.of(List.of(raised), earlier, BlockingStrictness.BALANCED);
    var section = VerdictDigest.foldUnlessBlocking("- listed", open.listed(), open);

    assertEquals("- listed", section);
    assertSame(raised, open.listed().getFirst());
    return mockingDetails(raised).getInvocations().stream()
        .filter(call -> call.getMethod().getName().equals("line"))
        .count();
  }

  // A copy is found by its line and its title read without case or the blanks around it, as
  // before; a title that only differs past that, or another line, is another finding.
  @Test
  void aListingBlocksWhenOneOfItsFindingsIsAnEntryThatBlocks() {
    var blocking =
        new Finding(
            RiskLevel.CRITICAL, Confidence.HIGH, "src/A.java", 7, "Ünder Flow", "d", null, null);
    var open = WeighedFindings.of(List.of(blocking), List.of(), BlockingStrictness.BALANCED);
    var copy =
        new Finding(
            RiskLevel.LOW, Confidence.LOW, "src/A.java", 7, " üNDER fLOW ", "d", null, null);
    var otherLine =
        new Finding(RiskLevel.LOW, Confidence.LOW, "src/A.java", 8, "Ünder Flow", "d", null, null);
    var otherTitle =
        new Finding(RiskLevel.LOW, Confidence.LOW, "src/A.java", 7, "Under Flow", "d", null, null);
    var untitled =
        new Finding(RiskLevel.LOW, Confidence.LOW, "src/A.java", 7, null, "d", null, null);

    assertEquals("- x", VerdictDigest.foldUnlessBlocking("- x", List.of(otherLine, copy), open));
    assertTrue(
        VerdictDigest.foldUnlessBlocking("- x", List.of(otherLine, otherTitle, untitled), open)
            .startsWith("<details>"));
    assertTrue(open.blocks(copy));
    assertFalse(open.blocks(untitled));
  }
}
