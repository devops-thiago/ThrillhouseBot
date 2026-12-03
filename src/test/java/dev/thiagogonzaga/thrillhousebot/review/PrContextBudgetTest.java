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
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.TokenCounter;
import org.junit.jupiter.api.Test;

/** Unit tests for the PR-context bound applied on the verification call (#736). */
class PrContextBudgetTest {

  /** The shipped per-call input budget: {@code 48000 * 0.9 - 8192}. */
  private static final int SHIPPED_BUDGET = 35_008;

  private final TokenCounter counter = new TokenCounter();

  /** A GitHub-maximum description, as ordinary prose. */
  private static String maximumDescription() {
    return "The author's stated intent for this change. ".repeat(1525);
  }

  @Test
  void keepsTheFenceAroundWhatSurvivesAndDisclosesTheCut() {
    var block = PromptTemplateEscaper.fence(PromptSections.prContext("T", maximumDescription()));

    var bounded = PrContextBudget.bound(block, SHIPPED_BUDGET, counter);

    var fenceLine = block.substring(0, block.indexOf('\n'));
    assertTrue(counter.estimateTokens(bounded) <= SHIPPED_BUDGET / 10);
    assertTrue(bounded.startsWith(fenceLine + "\n"));
    assertTrue(bounded.endsWith(PrContextBudget.TRUNCATION_NOTICE));
    assertTrue(bounded.contains("\n" + fenceLine + "\n" + PrContextBudget.TRUNCATION_NOTICE));
    assertTrue(bounded.contains("Title: T\nDescription:\nThe author's stated intent"));
  }

  @Test
  void theSameDescriptionKeepsTheSameTextUnderEveryFence() {
    // #1627 review: the block arrives fenced afresh on each review. With its fences sized at the
    // fixed width, how much of the description survives does not depend on the draw.
    var kept = new java.util.HashSet<String>();
    for (int i = 0; i < 100; i++) {
      var block = PromptTemplateEscaper.fence(PromptSections.prContext("T", maximumDescription()));
      var bounded = PrContextBudget.bound(block, SHIPPED_BUDGET, counter);
      assertTrue(counter.estimateTokens(bounded) <= SHIPPED_BUDGET / 10);
      var fenced =
          bounded.substring(
              0, bounded.length() - ("\n" + PrContextBudget.TRUNCATION_NOTICE).length());
      kept.add(PromptTemplateEscaper.unfence(fenced));
    }

    assertEquals(1, kept.size(), kept.size() + " different cuts");
  }

  /** A line shaped as a fence line, with a token no draw made: text a pull request can write. */
  private static final String FENCE_LOOKALIKE =
      PromptTemplateEscaper.fencePrefix() + "ffffffffffffffffffffffffffffffff]]";

  @Test
  void aDescriptionOfFenceLookalikesThatFitsIsNotCut() {
    // #1627 review: the bound triggered on a measure that rewrote the lookalikes as real fences and
    // cut on the live one, so a description that fits got the truncation notice with nothing cut.
    var block =
        PromptTemplateEscaper.fence(
            PromptSections.prContext("T", (FENCE_LOOKALIKE + "\n").repeat(100)));

    assertSame(block, PrContextBudget.bound(block, SHIPPED_BUDGET, counter));
  }

  @Test
  void aCutDescriptionFitsTheCapAsItIsSized() {
    // #1627 review: the trigger and the cut use one measure, so what is sent is within the cap.
    var block =
        PromptTemplateEscaper.fence(
            PromptSections.prContext(
                "T", (FENCE_LOOKALIKE + "\nThe author's stated intent.\n").repeat(400)));

    var bounded = PrContextBudget.bound(block, SHIPPED_BUDGET, counter);

    assertTrue(bounded.endsWith(PrContextBudget.TRUNCATION_NOTICE));
    assertTrue(
        counter.estimateTokens(PromptTemplateEscaper.forBudgeting(bounded)) <= SHIPPED_BUDGET / 10);
  }

  @Test
  void aCapBelowTheFencesAndNoticeLeavesTheEmptyFenceAndNoticeAndBoundsNoFurther() {
    // #1627 review: the fences and the notice are the floor of a cut. Below it the bound keeps that
    // floor, documented as over the cap, and bounding it again leaves it as it is.
    var block = PromptTemplateEscaper.fence(PromptSections.prContext("T", maximumDescription()));
    var fence = block.substring(0, block.indexOf('\n'));

    var floor = PrContextBudget.bound(block, 1_000, counter);

    assertEquals(fence + "\n\n" + fence + "\n" + PrContextBudget.TRUNCATION_NOTICE, floor);
    assertSame(floor, PrContextBudget.bound(floor, 1_000, counter));
  }

  @Test
  void repeatedLookalikesInTheDescriptionDoNotShrinkTheCut() {
    // #1627 review: the cut sized the body outside its fence, where repeated lookalike lines pair
    // up and size at the fixed width, while the trigger sized them as written inside the fence. It
    // cut to about half the cap. Sized inside its fence, the cut fills the cap as the trigger
    // measures it.
    var block =
        PromptTemplateEscaper.fence(
            PromptSections.prContext(
                "T", (FENCE_LOOKALIKE + "\nThe author's stated intent.\n").repeat(400)));

    var bounded = PrContextBudget.bound(block, SHIPPED_BUDGET, counter);

    var sized = counter.estimateTokens(PromptTemplateEscaper.forBudgeting(bounded));
    assertTrue(sized <= SHIPPED_BUDGET / 10, sized + " over the cap");
    assertTrue(sized >= SHIPPED_BUDGET / 10 - 60, sized + " left most of the cap unused");
    assertSame(bounded, PrContextBudget.bound(bounded, SHIPPED_BUDGET, counter));
  }

  /** A counter that charges {@code extra} tokens for the closing fence joined to the notice. */
  private static TokenCounter chargingTheSeam(int extra) {
    return new TokenCounter() {
      @Override
      public int estimateTokens(String text) {
        var seam = text != null && text.contains("]]\n" + PrContextBudget.TRUNCATION_NOTICE);
        return super.estimateTokens(text) + (seam ? extra : 0);
      }
    };
  }

  @Test
  void aCutWhoseSeamCostsMoreThanItsPartsGivesUpBodyUntilTheWholeFits() {
    // #1627 review: the notice is measured apart from the fenced body, and the whole is checked.
    // Where joining them costs more, that excess comes off the body.
    var seamed = chargingTheSeam(40);
    var block = PromptTemplateEscaper.fence(PromptSections.prContext("T", maximumDescription()));

    var bounded = PrContextBudget.bound(block, SHIPPED_BUDGET, seamed);

    assertTrue(
        seamed.estimateTokens(PromptTemplateEscaper.forBudgeting(bounded)) <= SHIPPED_BUDGET / 10);
    assertTrue(PrContextBudget.bound(block, SHIPPED_BUDGET, counter).length() > bounded.length());
    assertSame(bounded, PrContextBudget.bound(bounded, SHIPPED_BUDGET, seamed));
  }

  @Test
  void onlyTheFloorOfACutIsLeftAsItIsOverTheCap() {
    var unfencedFloor = "\n" + PrContextBudget.TRUNCATION_NOTICE;
    assertSame(unfencedFloor, PrContextBudget.bound(unfencedFloor, 100, counter));
    // Text that only ends in the notice, or a cut with a body, is cut again under a smaller cap.
    var authored = "Title: T " + "word ".repeat(200) + "\n" + PrContextBudget.TRUNCATION_NOTICE;
    assertNotSame(authored, PrContextBudget.bound(authored, 1_000, counter));
    var cut =
        PrContextBudget.bound(
            PromptTemplateEscaper.fence(PromptSections.prContext("T", maximumDescription())),
            SHIPPED_BUDGET,
            counter);
    var smaller = PrContextBudget.bound(cut, 10_000, counter);
    assertTrue(smaller.length() < cut.length());
    assertTrue(counter.estimateTokens(PromptTemplateEscaper.forBudgeting(smaller)) <= 1_000);
  }

  @Test
  void boundsAnUnfencedBlockWithoutInventingAFence() {
    var block = PromptSections.prContext("T", maximumDescription());

    var bounded = PrContextBudget.bound(block, SHIPPED_BUDGET, counter);

    assertFalse(bounded.contains(PromptTemplateEscaper.fencePrefix()));
    assertTrue(bounded.startsWith("Title: T\nDescription:\n"));
    assertTrue(bounded.endsWith("\n" + PrContextBudget.TRUNCATION_NOTICE));
    assertTrue(counter.estimateTokens(bounded) <= SHIPPED_BUDGET / 10);
  }

  @Test
  void boundsABlockTooShortToCarryAFence() {
    // A two-line block has no fence to preserve — the whole of it is content, and the bound still
    // has to hold. Driven by a budget small enough that an ordinary block overruns its share.
    var block = "Title: T\nDescription: " + "budget ".repeat(200);

    var bounded = PrContextBudget.bound(block, 1500, counter);

    assertTrue(bounded.startsWith("Title: T\nDescription: budget"));
    assertTrue(bounded.endsWith("\n" + PrContextBudget.TRUNCATION_NOTICE));
    assertFalse(bounded.contains(PromptTemplateEscaper.fencePrefix()));
  }

  @Test
  void leavesABlockWithinItsShareUntouched() {
    var block = PromptTemplateEscaper.fence(PromptSections.prContext("T", "Fixes the parser."));

    assertSame(block, PrContextBudget.bound(block, SHIPPED_BUDGET, counter));
  }

  @Test
  void leavesEveryBlockUntouchedWhenBudgetingIsDisabled() {
    // The planner reports Integer.MAX_VALUE for an explicit max-input-tokens <= 0. That is the
    // operator asking for no cap, and this is not the place to reintroduce one.
    var block = PromptTemplateEscaper.fence(PromptSections.prContext("T", maximumDescription()));

    assertSame(block, PrContextBudget.bound(block, Integer.MAX_VALUE, counter));
    assertSame("", PrContextBudget.bound("", Integer.MAX_VALUE, counter));
  }

  @Test
  void cutsOnACodePointBoundary() {
    // The cut must never split a surrogate pair: a lone half is not text the model can read, and
    // the block is handed straight to the prompt.
    var block = PromptSections.prContext("T", "😀".repeat(20_000));

    var bounded = PrContextBudget.bound(block, SHIPPED_BUDGET, counter);

    var body = bounded.substring(0, bounded.length() - PrContextBudget.TRUNCATION_NOTICE.length());
    assertEquals(
        body,
        new String(
            body.getBytes(java.nio.charset.StandardCharsets.UTF_8),
            java.nio.charset.StandardCharsets.UTF_8));
  }
}
