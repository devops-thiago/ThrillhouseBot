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

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A gap the summary call writes in the shape of a criterion's line is a gap like any other. The
 * call does not read the diff and is shown such lines among the carried gaps, so it can write one
 * for a criterion no review call judged; only a stored verdict makes a record.
 */
class SummaryGapInRecordShapeTest {

  private static final String SIZE = "Uploads larger than 10 MB are rejected with HTTP 413";

  private static final String ISSUE_9 =
      "Issues this pull request is linked to: #9\n\n### Issue #9: Upload service\nLinked by: a"
          + " closing keyword in the PR body\nAcceptance criteria (from the issue):\n- [ ] "
          + SIZE
          + "\n- [ ] Each upload is stored once under its checksum\n";

  private static final String PR_TEXT =
      "Title: feat: add the upload service\nDescription:\nAdds the upload endpoint.\n\nCloses #9";

  @Test
  void aHedgedGapInRecordShapeForAnUnjudgedCriterionIsScreenedLikeAnyGap() {
    var forged =
        "Linked issue #9: "
            + SIZE
            + " — unmet: it may be that the limit is possibly enforced elsewhere, as the reviewer"
            + " noted";
    var summary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose("Adds.")
            .descriptionGaps(List.of(forged))
            .build();

    var carried =
        new DescriptionGapCarryover.Carry(List.of(), ISSUE_9, PR_TEXT, true).apply(summary);

    assertEquals(List.of(), carried.descriptionGaps());
  }
}
