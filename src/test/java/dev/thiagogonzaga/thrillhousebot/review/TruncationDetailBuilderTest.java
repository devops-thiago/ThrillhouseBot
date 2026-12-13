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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import dev.thiagogonzaga.thrillhousebot.review.ReviewResult.TruncationDetail;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TruncationDetailBuilderTest {

  /** A detail with every component away from the value the builder starts it at. */
  private static TruncationDetail full() {
    return new TruncationDetail(
        List.of("omitted.java"),
        List.of("clipped.java"),
        List.of("patchless.png"),
        List.of("skipped.java"),
        List.of("cut.java"),
        List.of("failed.java"),
        SummaryDegradation.RESPONSE_CUT,
        new VerificationCoverage(9, 4),
        Map.of("failed.java", "timeout"));
  }

  @Test
  void aBuiltDetailStartsWithNothingUncovered() {
    var built = TruncationDetail.builder().build();

    assertEquals(
        new TruncationDetail(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            SummaryDegradation.NONE,
            VerificationCoverage.EMPTY,
            Map.of()),
        built);
    assertEquals(TruncationDetail.EMPTY, built);
  }

  @Test
  void eachFileClassIsSetOnItsOwnComponent() {
    var built =
        TruncationDetail.builder()
            .omittedFileNames(List.of("omitted.java"))
            .clippedFileNames(List.of("clipped.java"))
            .patchlessFileNames(List.of("patchless.png"))
            .spendCeilingSkippedFileNames(List.of("skipped.java"))
            .responseCutFileNames(List.of("cut.java"))
            .callFailedFileNames(List.of("failed.java"))
            .summaryDegradation(SummaryDegradation.RESPONSE_CUT)
            .verification(new VerificationCoverage(9, 4))
            .callFailureCauses(Map.of("failed.java", "timeout"))
            .build();

    assertEquals(full(), built);
  }

  @Test
  void aComponentSetToNullBuildsAsTheRecordReadsIt() {
    var built =
        TruncationDetail.builder()
            .omittedFileNames(null)
            .clippedFileNames(null)
            .patchlessFileNames(null)
            .spendCeilingSkippedFileNames(null)
            .responseCutFileNames(null)
            .callFailedFileNames(null)
            .summaryDegradation(null)
            .verification(null)
            .callFailureCauses(null)
            .build();

    assertEquals(TruncationDetail.EMPTY, built);
  }

  @Test
  void aCopyThroughTheBuilderKeepsEveryComponent() throws ReflectiveOperationException {
    var original = full();

    assertEquals(original, original.toBuilder().build());
    // The equality above proves a component is copied only when it differs from the builder's
    // default here. A component added to the record must be given such a value in full().
    for (var component : TruncationDetail.class.getRecordComponents()) {
      assertNotEquals(
          component.getAccessor().invoke(TruncationDetail.EMPTY),
          component.getAccessor().invoke(original),
          component.getName() + " is at its default, so the copy is not checked for it");
    }
  }

  @Test
  void aCopyChangesOnlyTheComponentItSets() {
    var original = full();

    var copy = original.toBuilder().clippedFileNames(List.of()).build();

    assertEquals(List.of(), copy.clippedFileNames());
    assertEquals(original, copy.toBuilder().clippedFileNames(List.of("clipped.java")).build());
  }
}
