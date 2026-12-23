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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link FollowUpAnalyzer#isOwnRejection}: a rejected claim is a carried finding's own when it says
 * what the finding says, wherever in the file it sat. The pipeline's cases are in {@code
 * FindingPipelineTest}; these are the edges of the rule itself.
 */
class OwnRejectionTest {

  private static ReviewResponse.Finding finding(
      String risk, String file, int line, String title, String description) {
    return ReviewResponse.Finding.builder()
        .risk(risk)
        .confidence("high")
        .file(file)
        .line(line)
        .title(title)
        .description(description)
        .build();
  }

  private static final ReviewResponse.Finding CARRIED =
      finding(
          "high",
          "src/Refunds.java",
          10,
          "Missing authorization check before issuing the refund",
          "The handler never compares the order's owner with the caller.");

  private static ReviewResponse.Finding far(String title, String description) {
    return finding("critical", CARRIED.file(), 300, title, description);
  }

  @Test
  void theTitleAndTheDescriptionTogetherAreTheFindingItselfAnywhereInTheFile() {
    var both = far("MISSING authorization-check before issuing the refund!", CARRIED.description());

    assertTrue(FollowUpAnalyzer.isOwnRejection(CARRIED, both));
    assertTrue(FollowUpAnalyzer.mayBeOwnRejection(CARRIED, both));
  }

  @Test
  void theTitleAloneOrTheDescriptionAloneSettlesNothing() {
    for (var one :
        List.of(
            far(CARRIED.title(), "Other words."),
            far("Owner is not checked", CARRIED.description()))) {
      assertFalse(FollowUpAnalyzer.isOwnRejection(CARRIED, one), one.toString());
      assertTrue(FollowUpAnalyzer.mayBeOwnRejection(CARRIED, one), one.toString());
    }
  }

  @Test
  void anotherFileOrOtherWordsIsAnotherClaim() {
    for (var other :
        List.of(
            finding("high", "src/Payouts.java", 300, CARRIED.title(), CARRIED.description()),
            far(
                "Missing idempotency check before issuing the refund",
                "A retried request pays the customer twice."))) {
      assertFalse(FollowUpAnalyzer.isOwnRejection(CARRIED, other), other.toString());
      assertFalse(FollowUpAnalyzer.mayBeOwnRejection(CARRIED, other), other.toString());
    }
  }

  /** A text with no word in it is nobody's own: two findings without a title are not one. */
  @Test
  void aTitleOrDescriptionWithoutAWordIdentifiesNothing() {
    var untitled = finding("high", "src/Refunds.java", 10, " ", "The owner is never compared.");

    assertFalse(
        FollowUpAnalyzer.mayBeOwnRejection(
            untitled, finding("high", "src/Refunds.java", 300, "—", "The total can wrap.")));
    assertFalse(
        FollowUpAnalyzer.mayBeOwnRejection(
            finding("high", "src/Refunds.java", 10, "Owner unchecked", null),
            finding("high", "src/Refunds.java", 300, "Total wraps", null)));
    assertFalse(
        FollowUpAnalyzer.isOwnRejection(
            finding("high", "src/Refunds.java", 10, " ", " "),
            finding("high", "src/Refunds.java", 300, " ", " ")));
    assertFalse(
        FollowUpAnalyzer.mayBeOwnRejection(
            finding("high", null, 10, "Owner unchecked", "d"),
            finding("high", null, 300, "Owner unchecked", "d")));
  }

  /**
   * One title on two lines that read the same, 80 lines apart, under descriptions of their own: two
   * defects. The shared line settles nothing, so the rejection of one is not the other's own, and
   * only may be. The pipeline's cases cannot hold this row, since a carried finding there quotes no
   * line of the file it is placed on.
   */
  @Test
  void oneTitleOnTwoLinesThatReadTheSameIsNotTheFindingItself() {
    var load =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/Config.java")
            .line(40)
            .title("Exception swallowed")
            .description("loadConfig hides a failed read of the file.")
            .suggestionOld("} catch (IOException e) {")
            .build();
    var save =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/Config.java")
            .line(120)
            .title("Exception swallowed")
            .description("saveConfig reports success after a failed write.")
            .suggestionOld("} catch (IOException e) {")
            .build();

    assertFalse(FollowUpAnalyzer.isOwnRejection(load, save));
    assertTrue(FollowUpAnalyzer.mayBeOwnRejection(load, save));
  }
}
