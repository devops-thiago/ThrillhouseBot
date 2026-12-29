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
import static org.junit.jupiter.api.Assertions.assertSame;

import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VerifierRejectionMemory} (#711). */
class VerifierRejectionMemoryTest {

  private final VerifierRejectionMemory memory = new VerifierRejectionMemory();

  private static ReviewSession session(String headSha) {
    return ReviewSession.create(TestScopes.scope("owner/repo"), "owner/repo", 70, "PR", headSha);
  }

  private static ReviewResponse.Finding finding(String file, int line, String title) {
    return ReviewResponse.Finding.builder()
        .risk("critical")
        .confidence("high")
        .file(file)
        .line(line)
        .title(title)
        .description("description of the claim")
        .suggestionOld("old")
        .suggestionNew("new")
        .build();
  }

  private static ReviewResponse response(ReviewResponse.Finding... findings) {
    return ReviewResponse.builder()
        .findings(List.of(findings))
        .summary(
            ReviewResponse.Summary.builder()
                .totalFindings(findings.length)
                .critical(findings.length)
                .overallAssessment("assessment")
                .prPurpose("purpose")
                .build())
        .build();
  }

  private static List<String> titlesOf(ReviewResponse response) {
    return response.findings().stream().map(ReviewResponse.Finding::title).toList();
  }

  @Test
  void recallsARejectionReachedOnTheSameHead() {
    var head = session("2659f683");
    var claim = finding("Repositories/ReservationRepository.cs", 31, "Concatenated SQL");
    memory.remember(head, List.of(claim), List.of());

    var next = memory.withoutRejectionsOnThisHead(session("2659f683"), response(claim));

    assertEquals(List.of(), titlesOf(next));
    assertEquals(0, next.summary().totalFindings(), "the summary counts are recomputed");
    assertEquals("assessment", next.summary().overallAssessment(), "the prose fields survive");
  }

  /** The model rewords a title between rounds; the claim underneath is the same one. */
  @Test
  void recallsARejectionRaisedAgainUnderADifferentWording() {
    memory.remember(
        session("2659f683"),
        List.of(finding("src/Repo.cs", 31, "Concatenated SQL reaches the query")),
        List.of());

    var reworded = finding("src/Repo.cs", 32, "Concatenated SQL reaches the query unparameterized");
    var next = memory.withoutRejectionsOnThisHead(session("2659f683"), response(reworded));

    assertEquals(List.of(), titlesOf(next));
  }

  /**
   * The memory asks whether this claim was already rejected on this head, at whatever grade it
   * comes back: a claim rejected as MEDIUM and raised again as HIGH or CRITICAL in other words is
   * the rejected claim. Matched the strict way a new blocking finding is matched against an open
   * thread, it reached the verifier again, and was posted at a blocking grade when that call failed
   * open.
   */
  @Test
  void recallsARejectionRaisedAgainAtABlockingGradeInOtherWords() {
    var file = "src/server.js";
    var rejected =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file(file)
            .line(32)
            .title("req.body is dereferenced without a null check in createUser")
            .description(
                "createUser reads req.body.user.id on line 32 with no check that req.body exists. A"
                    + " POST with no JSON body, or with a content type the body parser skips, leaves"
                    + " req.body undefined and the handler throws a TypeError, which Express turns"
                    + " into a 500.")
            .build();
    var titles =
        List.of(
            "Missing body validation lets an empty POST throw a TypeError",
            "POST /users throws on requests without a JSON body");
    var descriptions =
        List.of(
            "Nothing validates the request body before createUser uses it. An empty POST makes"
                + " req.body undefined, and reading req.body.user.id throws a TypeError. The"
                + " handler should reject the request with a 400 when the body is missing.",
            "A request to POST /users that carries no JSON body reaches createUser with req.body"
                + " undefined. The first property access, req.body.user.id, throws a TypeError"
                + " and the server answers 500. Validate the body and return 400.");
    memory.remember(session("2659f683"), List.of(rejected), List.of());

    for (var risk : List.of("high", "critical")) {
      for (var k = 0; k < titles.size(); k++) {
        var again =
            ReviewResponse.Finding.builder()
                .risk(risk)
                .confidence("high")
                .file(file)
                .line(44 + 6 * k)
                .title(titles.get(k))
                .description(descriptions.get(k))
                .build();
        var next = memory.withoutRejectionsOnThisHead(session("2659f683"), response(again));

        assertEquals(List.of(), titlesOf(next), risk + " " + titles.get(k));
      }
    }
  }

  @Test
  void keepsAFindingTheAuditNeverRejected() {
    memory.remember(session("2659f683"), List.of(finding("src/A.cs", 3, "Rejected")), List.of());

    var other = response(finding("src/B.cs", 9, "A different defect entirely"));
    var next = memory.withoutRejectionsOnThisHead(session("2659f683"), other);

    assertSame(other, next, "a response with nothing to drop is returned unchanged");
  }

  @Test
  void forgetsARejectionOnceTheHeadMoves() {
    var claim = finding("src/A.cs", 3, "Concatenated SQL");
    memory.remember(session("2659f683"), List.of(claim), List.of());

    var afterPush = memory.withoutRejectionsOnThisHead(session("9c1d4e07"), response(claim));

    assertEquals(List.of("Concatenated SQL"), titlesOf(afterPush));
  }

  /** The head is compared case-insensitively, as GitHub's own SHAs are spelled either way. */
  @Test
  void recallsARejectionWhenTheHeadIsSpelledInAnotherCase() {
    var claim = finding("src/A.cs", 3, "Concatenated SQL");
    memory.remember(session("2659F683"), List.of(claim), List.of());

    assertEquals(
        List.of(),
        titlesOf(memory.withoutRejectionsOnThisHead(session("2659f683"), response(claim))));
  }

  @Test
  void aPushReplacesTheEntryRatherThanAddingToIt() {
    var first = finding("src/A.cs", 3, "Rejected before the push");
    var second = finding("src/B.cs", 9, "Rejected after the push");
    memory.remember(session("2659f683"), List.of(first), List.of());
    memory.remember(session("9c1d4e07"), List.of(second), List.of());

    var next = memory.withoutRejectionsOnThisHead(session("9c1d4e07"), response(first, second));

    assertEquals(
        List.of("Rejected before the push"),
        titlesOf(next),
        "only the rejection reached on the current head is recalled");
    assertEquals(1, memory.size(), "the pull request holds one entry");
  }

  @Test
  void accumulatesRejectionsAcrossRoundsOnOneHead() {
    var first = finding("src/A.cs", 3, "Rejected in round one");
    var second = finding("src/B.cs", 9, "Rejected in round two");
    memory.remember(session("2659f683"), List.of(first), List.of());
    memory.remember(session("2659f683"), List.of(second), List.of());

    var next = memory.withoutRejectionsOnThisHead(session("2659f683"), response(first, second));

    assertEquals(List.of(), titlesOf(next));
  }

  @Test
  void rememberNothingWhenTheAuditKeptEveryCandidate() {
    var kept = finding("src/A.cs", 3, "Confirmed");
    // Verification lowers risk and confidence and keeps the location and title, so the difference
    // the memory is taken on must not read a downgrade as a rejection.
    var downgraded =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file("src/A.cs")
            .line(3)
            .title("Confirmed")
            .description("description of the claim")
            .suggestionOld("old")
            .suggestionNew("new")
            .build();
    memory.remember(session("2659f683"), List.of(kept), List.of(downgraded));

    assertEquals(0, memory.size(), "a round that rejected nothing remembers nothing");
    assertEquals(
        List.of("Confirmed"),
        titlesOf(memory.withoutRejectionsOnThisHead(session("2659f683"), response(kept))));
  }

  /**
   * The published side is read by the same anchor. A finding that cites no file is skipped there
   * too, so it can neither stand in for a rejected candidate nor be mistaken for one.
   */
  @Test
  void readsThePublishedSetByTheSameAnchor() {
    var rejected = finding("src/A.cs", 3, "Rejected");
    var anchorless = finding("", 0, "Nowhere in particular");
    memory.remember(session("2659f683"), List.of(rejected, anchorless), List.of(anchorless));

    assertEquals(
        List.of(),
        titlesOf(memory.withoutRejectionsOnThisHead(session("2659f683"), response(rejected))),
        "the anchored candidate the audit dropped is remembered");
  }

  @Test
  void rememberNothingForAFindingThatCitesNoFile() {
    var anchorless = finding("", 0, "Nowhere in particular");
    memory.remember(session("2659f683"), List.of(anchorless), List.of());

    assertEquals(0, memory.size());
  }

  @Test
  void rememberNothingWithoutARepositoryOrAHead() {
    var claim = finding("src/A.cs", 3, "Concatenated SQL");
    memory.remember(
        ReviewSession.create(TestScopes.scope(""), "", 70, "PR", "2659f683"),
        List.of(claim),
        List.of());
    memory.remember(
        ReviewSession.create(TestScopes.scope("owner/repo"), "owner/repo", 70, "PR", null),
        List.of(claim),
        List.of());

    assertEquals(0, memory.size());
    assertEquals(
        List.of("Concatenated SQL"),
        titlesOf(
            memory.withoutRejectionsOnThisHead(
                ReviewSession.create(TestScopes.scope("owner/repo"), "owner/repo", 70, "PR", " "),
                response(claim))),
        "a session with no head recalls nothing either");
  }

  @Test
  void anEmptyFindingListIsReturnedUnchanged() {
    var empty = response();
    assertSame(empty, memory.withoutRejectionsOnThisHead(session("2659f683"), empty));
  }

  @Test
  void aPullRequestWithNothingRememberedIsReturnedUnchanged() {
    var raised = response(finding("src/A.cs", 3, "Concatenated SQL"));
    assertSame(raised, memory.withoutRejectionsOnThisHead(session("2659f683"), raised));
  }

  @Test
  void forgetsTheOldestRejectionsPastTheCap() {
    var head = session("2659f683");
    var rejected = new ArrayList<ReviewResponse.Finding>();
    for (var i = 0; i < VerifierRejectionMemory.MAX_REJECTIONS + 1; i++) {
      rejected.add(finding("src/F" + i + ".cs", 3, "Rejected claim number " + i));
    }
    memory.remember(head, rejected, List.of());

    var oldest = rejected.get(0);
    var newest = rejected.get(rejected.size() - 1);
    assertEquals(
        List.of(oldest.title()),
        titlesOf(memory.withoutRejectionsOnThisHead(session("2659f683"), response(oldest, newest))),
        "the oldest rejection is forgotten past the cap and the newest is still recalled");
  }

  @Test
  void evictsTheLeastRecentlyWrittenPullRequestPastTheCap() {
    var claim = finding("src/A.cs", 3, "Concatenated SQL");
    for (var pr = 1; pr <= VerifierRejectionMemory.MAX_PULL_REQUESTS + 1; pr++) {
      memory.remember(
          ReviewSession.create(TestScopes.scope("owner/repo"), "owner/repo", pr, "PR", "2659f683"),
          List.of(claim),
          List.of());
    }

    assertEquals(VerifierRejectionMemory.MAX_PULL_REQUESTS, memory.size());
    assertEquals(
        List.of("Concatenated SQL"),
        titlesOf(
            memory.withoutRejectionsOnThisHead(
                ReviewSession.create(
                    TestScopes.scope("owner/repo"), "owner/repo", 1, "PR", "2659f683"),
                response(claim))),
        "the first pull request written was evicted");
  }
}
