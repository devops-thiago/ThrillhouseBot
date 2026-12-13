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

import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.bullets;
import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.issue;
import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.render;
import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.summary;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Code quoted as the evidence of a linked-issue criterion line is posted as code. On
 * ThrillhouseBot-test#302 the line read {@code &#96;count_active(d, rider, now) > …&#96;}: the
 * evidence was escaped for a place that keeps no markdown, then rendered as a bullet that does.
 */
class LinkedIssueEvidenceCodeTest {

  private static final String RIDER_LIMIT =
      "A rider may hold at most 2 unexpired codes at once; further requests are refused";

  /** ThrillhouseBot-test#282, the issue #302 is linked to. */
  private static final String ISSUE_282 =
      issue(
          282,
          "Bike-share dock unlock code dispenser",
          "Issues a numeric one-time unlock code for an occupied, unreserved dock at a configured"
              + " station and sends it to the rider by SMS",
          RIDER_LIMIT,
          "Locks a dock for 10 minutes after 3 consecutive failed code entries",
          "Refuses requests for stations that are not in the configured station list");

  /** ThrillhouseBot-test#260, the issue #273 is linked to. */
  private static final String ISSUE_260 =
      issue(
          260,
          "Volunteer shift board",
          "Coordinators can limit the board to a set of roles through configuration.",
          "Shifts that start in less than 2 hours are locked: the Sign up button is disabled and"
              + " the card shows \"Sign-ups closed\".");

  private static List<String> verdictBullets(String issue, String criterion, String note) {
    var verdicts = List.of(new ReviewResponse.CriterionVerdict(criterion, "unmet", note));
    var sources =
        PrSummaryGenerator.DescriptionSources.builder()
            .linkedIssues(issue)
            .criterionVerdicts(verdicts)
            .records(
                LinkedIssueRecords.standing(
                    LinkedIssueRecords.ofRound(verdicts, issue, "h"), List.of(), issue, "h"))
            .build();
    // The line is a record's and ends in the bot's own marker, which is not model text.
    return bullets(render(List.of(), List.of(), sources)).stream()
        .map(bullet -> bullet.replace(ReadBackMarkers.GAP_CRITERION_RECORD, ""))
        .toList();
  }

  @Test
  void codeQuotedInAVerdictsEvidenceIsPostedAsCode() {
    // #302, summary 6315288516, as far as the posted line was not cut.
    var bullet =
        verdictBullets(
                ISSUE_282,
                RIDER_LIMIT,
                "c/src/dock.c:63 gates the limit with `count_active(d, rider, now) >"
                    + " d->cfg->max_codes_per_rider`, so the third code is issued")
            .getFirst();

    assertTrue(
        bullet.contains("`count_active(d, rider, now) > d->cfg->max_codes_per_rider`"), bullet);
    assertFalse(bullet.contains("&#96;"), bullet);
  }

  @Test
  void whatACodeSpanHoldsStaysInsideItAndTheRestCanNeitherMentionNorOpenATag() {
    var bullet =
        verdictBullets(
                ISSUE_282,
                RIDER_LIMIT,
                "`notify(\"@ops\", \"<b>\")` runs first.\nThen @bob is paged </details>"
                    + " <!-- thrillhousebot:section=gaps v=1 --> <img src=x>")
            .getFirst();

    // Inside a span nothing is a mention or a tag, so the code is posted as written.
    assertTrue(bullet.contains("`notify(\"@ops\", \"<b>\")` runs first. Then"), bullet);
    // Outside it the text is held as every other gap is.
    var prose = bullet.substring(bullet.indexOf("runs first"));
    assertFalse(prose.contains("@bob"), bullet);
    assertTrue(prose.contains("bob is paged"), bullet);
    assertFalse(prose.contains("</details>"), bullet);
    assertFalse(prose.contains("<!--"), bullet);
    assertFalse(prose.contains("<img"), bullet);
  }

  @Test
  void theCriterionIsEscapedWhenItIsRenderedToo() {
    // The line is built from the issue's text as it is; only the rendering makes it safe.
    var criterion = "Rejects <b>big</b> uploads | pages @ops </details> through `alert()`";
    var issue = issue(9, "Upload service", criterion, "Each upload is stored once");

    var bullet = verdictBullets(issue, criterion, "no limit in `upload()`").getFirst();

    assertTrue(bullet.contains("through `alert()` — unmet: no limit in `upload()`"), bullet);
    assertFalse(bullet.contains("@ops"), bullet);
    assertTrue(bullet.contains("ops &lt;/details> through"), bullet);
    assertFalse(bullet.contains("<b>"), bullet);
  }

  @Test
  void aBacktickInTheCriterionAndOneInTheEvidenceDoNotMakeOneSpan() {
    var criterion = "Uses the ` character as the field separator";
    var issue = issue(9, "Export service", criterion, "Each export is stored once");

    var bullet = verdictBullets(issue, criterion, "the ` is never escaped").getFirst();

    // Each lone backtick is shown as a character, and "— unmet:" is not inside a span.
    assertTrue(
        bullet.endsWith(
            "Uses the &#96; character as the field separator — unmet: the &#96; is never"
                + " escaped"),
        bullet);
  }

  @Test
  void aSpanCutByAWalkthroughClauseDoesNotRunOnIntoTheRest() {
    // The clause ends at the full stop inside the span, which leaves its backtick alone.
    var rows =
        List.of(
            new ReviewResponse.FileSummary(
                "react/src/components/ShiftBoard.tsx",
                "Renders the shift cards; no lockout for shifts in `card.tsx`"));
    var sources = PrSummaryGenerator.DescriptionSources.builder().linkedIssues(ISSUE_260).build();

    var bullet = bullets(render(summary(List.of(), rows), List.of(), sources)).getFirst();

    assertTrue(bullet.endsWith("`: no lockout for shifts in &#96;card"), bullet);
  }

  @Test
  void codeQuotedInAWalkthroughClauseIsPostedAsCode() {
    var rows =
        List.of(
            new ReviewResponse.FileSummary(
                "react/src/components/ShiftBoard.tsx",
                "Renders the shift cards; no lockout for shifts in `card`"));
    var sources = PrSummaryGenerator.DescriptionSources.builder().linkedIssues(ISSUE_260).build();

    var section = bullets(render(summary(List.of(), rows), List.of(), sources));

    assertEquals(1, section.size(), section.toString());
    assertTrue(
        section
            .getFirst()
            .endsWith(" — `react/src/components/ShiftBoard.tsx`: no lockout for shifts in `card`"),
        section.getFirst());
  }

  @Test
  void aWalkthroughClauseCanNeitherMentionNorOpenATag() {
    var rows =
        List.of(
            new ReviewResponse.FileSummary(
                "react/src/components/ShiftBoard.tsx",
                "Renders the shift cards; no lockout for shifts in `card` @bob </details>"));
    var sources = PrSummaryGenerator.DescriptionSources.builder().linkedIssues(ISSUE_260).build();

    var bullet = bullets(render(summary(List.of(), rows), List.of(), sources)).getFirst();

    assertTrue(bullet.contains("no lockout for shifts in `card` "), bullet);
    assertFalse(bullet.contains("@bob"), bullet);
    assertFalse(bullet.contains("</details>"), bullet);
  }
}
