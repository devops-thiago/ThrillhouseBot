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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.CompareResponse;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;

/**
 * A follow-up round that resolves a prior finding and reports the gap its fix left (#1388), built
 * from #1342: the fix of "member calls are attributed to every candidate" replaced the attribution
 * with {@code Call.madeOn}, which still attributes a call by substring.
 */
class GapLeftByFixTest {

  private static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));

  private static final String FILE =
      "src/main/java/dev/thiagogonzaga/thrillhousebot/review/RelatedReferences.java";

  private static final String HEAD = "headsha1";

  /** The head the newest prior round reviewed, and the head of the round that raised the prior. */
  private static final String NEWEST_HEAD = "newestsha";

  private static final String RAISING_HEAD = "raisingsha";

  private static final String PRIOR_QUOTE =
      "    referred.forEach(entry -> entry.members.addAll(members));";

  private static final String GAP_QUOTE =
      "        if (receiver == null ? line.contains(symbol) : namedAfter(receiver, symbol)) {";

  private static final String PATCH =
      """
      @@ -268,3 +268,10 @@
           var calls = memberCalls(changed);
           var referred = candidates(changed);
      +    for (var entry : referred) {
      +      calls.stream()
      +          .filter(call -> call.madeOn(entry.symbols))
      +          .forEach(call -> entry.members.add(call.member()));
      +    }
      +      for (var symbol : symbols) {
      +        if (receiver == null ? line.contains(symbol) : namedAfter(receiver, symbol)) {
      +          return true;
      """;

  private final FollowUpAnalyzer analyzer = new FollowUpAnalyzer(TestMappers.strict());

  private final DiffLineResolver diff = new DiffLineResolver(Map.of(FILE, PATCH));

  private final ReviewResponse.Finding prior =
      finding(
          270,
          "Member calls are attributed to every candidate a changed file referred to",
          PRIOR_QUOTE);

  private final ReviewResponse.Finding gap =
      finding(
          272,
          "Member calls are attributed to candidates a changed file only names by substring",
          GAP_QUOTE);

  private final String priorKey = key(prior);

  private final ReviewResponse roundOne = ReviewResponse.builder().findings(List.of(prior)).build();

  /** The prior finding's thread, answered by the maintainer. */
  private final List<GitHubReviewClient.PullRequestComment> threads =
      List.of(
          comment(
              11,
              null,
              "**🟡 MEDIUM — "
                  + prior.title()
                  + "**\n\nWhy it matters.\n\n"
                  + SuggestionFormatter.findingMarker(1),
              "thrillhousebot[bot]"),
          comment(12, 11L, "Replaced with Call.madeOn in 0e6f2e78.", "maintainer"));

  @Test
  void theGapIsTheSameDefectByTheFollowUpMatching() {
    assertTrue(
        FollowUpAnalyzer.isSameFinding(gap, prior),
        "the gap must read as a re-raise, or this suite tests nothing");
  }

  @Test
  void aGapLeftByTheFixOfAResolvedFindingIsKeptBesideTheResolution() throws Exception {
    var resolved = status("resolved", priorKey);
    var response =
        ReviewResponse.builder()
            .findings(List.of(gap))
            .previousFindingsStatus(List.of(resolved))
            .build();

    var kept =
        analyzer.dropRepliedDuplicates(
            response, json(roundOne), threads, BOT, KnownWriters.ALL, diff);
    var guarded =
        FollowUpAnalyzer.withoutOpenThreadDuplicates(
            kept, List.of(roundOne), threads, diff, Map.of(), BOT);

    assertEquals(List.of(gap), guarded.findings(), "the gap posts as a new finding");
    assertEquals(
        List.of(resolved), guarded.previousFindingsStatus(), "the prior finding stays resolved");
  }

  @Test
  void aRestatementOfAFindingLeftUnresolvedIsStillDropped() throws Exception {
    var response =
        ReviewResponse.builder()
            .findings(List.of(gap))
            .previousFindingsStatus(List.of(status("unresolved", priorKey)))
            .build();

    assertTrue(
        analyzer
            .dropRepliedDuplicates(response, json(roundOne), threads, BOT, KnownWriters.ALL, diff)
            .findings()
            .isEmpty());
  }

  @Test
  void aResolutionOfAnotherFindingDoesNotKeepTheRestatement() throws Exception {
    var response =
        ReviewResponse.builder()
            .findings(List.of(gap))
            .previousFindingsStatus(List.of(status("resolved", "0badc0de")))
            .build();

    assertTrue(
        analyzer
            .dropRepliedDuplicates(response, json(roundOne), threads, BOT, KnownWriters.ALL, diff)
            .findings()
            .isEmpty());
  }

  @Test
  void aResolutionThatEchoesNoKeyDoesNotKeepTheRestatement() throws Exception {
    var response =
        ReviewResponse.builder()
            .findings(List.of(gap))
            .previousFindingsStatus(List.of(status("resolved", null)))
            .build();

    assertTrue(
        analyzer
            .dropRepliedDuplicates(response, json(roundOne), threads, BOT, KnownWriters.ALL, diff)
            .findings()
            .isEmpty());
  }

  @Test
  void aFindingQuotingThePriorCodeIsARestatementEvenWhenReindented() throws Exception {
    var sameCode = finding(gap.line(), gap.title(), "  " + PRIOR_QUOTE.strip() + "\n");
    var response =
        ReviewResponse.builder()
            .findings(List.of(sameCode))
            .previousFindingsStatus(List.of(status("resolved", priorKey)))
            .build();

    assertTrue(
        analyzer
            .dropRepliedDuplicates(response, json(roundOne), threads, BOT, KnownWriters.ALL, diff)
            .findings()
            .isEmpty());
  }

  @Test
  void aQuoteHoldingOrHeldByThePriorCodeIsStillThePriorCode() {
    var resolvedNow = new FollowUpAnalyzer.Fixes(Set.of(priorKey), diff);
    var larger = finding(272, gap.title(), "    for (var entry : referred) {\n" + PRIOR_QUOTE);
    var part = finding(272, gap.title(), "entry.members.addAll(members)");

    assertFalse(FollowUpAnalyzer.leftByFix(larger, prior, 0, resolvedNow));
    assertFalse(FollowUpAnalyzer.leftByFix(part, prior, 0, resolvedNow));
  }

  @Test
  void aQuoteOfCodeThePullRequestLeftAsItWasIsARestatement() throws Exception {
    // The fix leaves its gap in the code it wrote, not in the unchanged line beside it.
    var neighbour = finding(269, gap.title(), "    var referred = candidates(changed);");
    var response =
        ReviewResponse.builder()
            .findings(List.of(neighbour))
            .previousFindingsStatus(List.of(status("resolved", priorKey)))
            .build();

    assertTrue(FollowUpAnalyzer.isSameFinding(neighbour, prior));
    assertTrue(
        analyzer
            .dropRepliedDuplicates(response, json(roundOne), threads, BOT, KnownWriters.ALL, diff)
            .findings()
            .isEmpty());
  }

  @Test
  void aQuoteThatReachesAnAddedLineOrThatTheDiffCannotPlaceCanStillBeAGap() {
    var fixes = new FollowUpAnalyzer.Fixes(Set.of(priorKey), diff);
    var reaching =
        finding(
            270,
            gap.title(),
            "    var referred = candidates(changed);\n    for (var entry : referred) {");
    var elsewhere = finding(272, gap.title(), "    return namedAfter(receiver, other);");

    assertTrue(FollowUpAnalyzer.leftByFix(reaching, prior, 0, fixes));
    assertTrue(FollowUpAnalyzer.leftByFix(elsewhere, prior, 0, fixes));
  }

  @Test
  void aFindingWithNoQuoteCannotShowItIsAboutOtherCode() {
    var resolvedNow = new FollowUpAnalyzer.Fixes(Set.of(priorKey), diff);

    assertFalse(FollowUpAnalyzer.leftByFix(finding(272, gap.title(), null), prior, 0, resolvedNow));
    assertFalse(
        FollowUpAnalyzer.leftByFix(finding(272, gap.title(), " \n"), prior, 0, resolvedNow));
    assertTrue(FollowUpAnalyzer.leftByFix(gap, prior, 0, resolvedNow));
  }

  @Test
  void aPriorWithNoQuoteIsLeftByAFixWhoseGapQuotesCode() {
    var unquoted = finding(prior.line(), prior.title(), null);

    assertTrue(
        FollowUpAnalyzer.leftByFix(
            gap, unquoted, 0, new FollowUpAnalyzer.Fixes(Set.of(key(unquoted)), diff)));
  }

  @Test
  void anEchoedKeyIsReadWhateverItsCaseAndPadding() throws Exception {
    var response =
        ReviewResponse.builder()
            .findings(List.of(gap))
            .previousFindingsStatus(List.of(status("RESOLVED", " " + priorKey.toUpperCase() + " ")))
            .build();

    assertEquals(
        List.of(gap),
        analyzer
            .dropRepliedDuplicates(response, json(roundOne), threads, BOT, KnownWriters.ALL, diff)
            .findings());
  }

  @Test
  void aQuoteOfLinesAsOldAsThePriorFindingIsARestatement() throws Exception {
    // The round that raised the prior finding already had the quoted line, line 276; the fix
    // since then wrote lines 270 to 274 only. The newest round raised nothing and still keeps its
    // place: its head had part of the fix, so the lines added since it are among the older
    // round's.
    var since = diffKnowing(Map.of(0, Set.of(272, 273), 1, Set.of(270, 271, 272, 273, 274)));
    var response =
        ReviewResponse.builder()
            .findings(List.of(gap))
            .previousFindingsStatus(List.of(status("resolved", priorKey)))
            .build();

    assertTrue(
        analyzer
            .dropRepliedDuplicates(response, rounds(), threads, BOT, KnownWriters.ALL, since)
            .findings()
            .isEmpty(),
        "a second thread would open on the defect the maintainer already answered");
  }

  @Test
  void aQuoteReachingALineWrittenSinceThePriorFindingIsStillAGap() throws Exception {
    var since = diffKnowing(Map.of(0, Set.of(), 1, Set.of(275, 276)));
    var response =
        ReviewResponse.builder()
            .findings(List.of(gap))
            .previousFindingsStatus(List.of(status("resolved", priorKey)))
            .build();
    var reaching =
        finding(274, gap.title(), "    }\n      for (var symbol : symbols) {\n" + GAP_QUOTE + "\n");

    assertEquals(
        List.of(gap),
        analyzer
            .dropRepliedDuplicates(response, rounds(), threads, BOT, KnownWriters.ALL, since)
            .findings());
    assertTrue(
        FollowUpAnalyzer.leftByFix(
            reaching,
            prior,
            1,
            new FollowUpAnalyzer.Fixes(Set.of(priorKey), diffKnowing(Map.of(1, Set.of(275))))));
  }

  @Test
  void aQuoteOfLinesAsOldAsThePriorFindingIsARestatementByTheComparisonsPatches() throws Exception {
    // What the comparisons with the two round heads list: the fix wrote lines 270 to 274 after the
    // round that raised the prior finding, and the newest round's head already had two of them.
    var since =
        diffComparing(
            Map.of(
                NEWEST_HEAD,
                """
                @@ -270,3 +270,5 @@
                     for (var entry : referred) {
                       calls.stream()
                +          .filter(call -> call.madeOn(entry.symbols))
                +          .forEach(call -> entry.members.add(call.member()));
                     }
                """,
                RAISING_HEAD,
                """
                @@ -268,5 +268,10 @@
                     var calls = memberCalls(changed);
                     var referred = candidates(changed);
                +    for (var entry : referred) {
                +      calls.stream()
                +          .filter(call -> call.madeOn(entry.symbols))
                +          .forEach(call -> entry.members.add(call.member()));
                +    }
                       for (var symbol : symbols) {
                         if (receiver == null ? line.contains(symbol) : namedAfter(receiver, symbol)) {
                           return true;
                """));
    var response =
        ReviewResponse.builder()
            .findings(List.of(gap))
            .previousFindingsStatus(List.of(status("resolved", priorKey)))
            .build();

    assertTrue(since.quotesOnlyLinesUnchangedSince(1, FILE, GAP_QUOTE, gap.line()));
    assertTrue(
        analyzer
            .dropRepliedDuplicates(response, rounds(), threads, BOT, KnownWriters.ALL, since)
            .findings()
            .isEmpty(),
        "a second thread would open on the defect the maintainer already answered");
  }

  @Test
  void aQuoteOfALineWrittenSinceThePriorFindingIsAGapByTheComparisonsPatches() throws Exception {
    // The newest round's head already had the quoted line, which the round before it did not.
    var since =
        diffComparing(
            Map.of(
                NEWEST_HEAD,
                """
                @@ -273,2 +273,3 @@
                           .forEach(call -> entry.members.add(call.member()));
                +    }
                       for (var symbol : symbols) {
                """,
                RAISING_HEAD,
                """
                @@ -268,2 +268,10 @@
                     var calls = memberCalls(changed);
                     var referred = candidates(changed);
                +    for (var entry : referred) {
                +      calls.stream()
                +          .filter(call -> call.madeOn(entry.symbols))
                +          .forEach(call -> entry.members.add(call.member()));
                +    }
                +      for (var symbol : symbols) {
                +        if (receiver == null ? line.contains(symbol) : namedAfter(receiver, symbol)) {
                +          return true;
                """));
    var response =
        ReviewResponse.builder()
            .findings(List.of(gap))
            .previousFindingsStatus(List.of(status("resolved", priorKey)))
            .build();

    assertTrue(since.quotesOnlyLinesUnchangedSince(0, FILE, GAP_QUOTE, gap.line()));
    assertEquals(
        List.of(gap),
        analyzer
            .dropRepliedDuplicates(response, rounds(), threads, BOT, KnownWriters.ALL, since)
            .findings());
  }

  @Test
  void aRoundWhoseChangedLinesAreNotKnownKeepsTheGap() throws Exception {
    var response =
        ReviewResponse.builder()
            .findings(List.of(gap))
            .previousFindingsStatus(List.of(status("resolved", priorKey)))
            .build();

    assertEquals(
        List.of(gap),
        analyzer
            .dropRepliedDuplicates(
                response, rounds(), threads, BOT, KnownWriters.ALL, diffKnowing(Map.of()))
            .findings());
  }

  /** The newest round, which raised nothing, and then the round that raised the prior finding. */
  private List<String> rounds() throws JacksonException {
    var mapper = TestMappers.strict();
    return List.of(
        mapper.writeValueAsString(ReviewResponse.builder().build()),
        mapper.writeValueAsString(roundOne));
  }

  /** The diff, knowing the lines of the file added since each of the given prior rounds. */
  private static DiffLineResolver diffKnowing(Map<Integer, Set<Integer>> addedSince) {
    return new DiffLineResolver(
        Map.of(FILE, PATCH),
        List.of(),
        DiffLineResolver.HeadFiles.NONE,
        new DiffLineResolver.RoundChanges() {
          @Override
          public DiffLineResolver.FileChange since(int round, String path) {
            return DiffLineResolver.FileChange.CHANGED;
          }

          @Override
          public Optional<Set<Integer>> addedLinesSince(int round, String path) {
            return FILE.equals(path)
                ? Optional.ofNullable(addedSince.get(round))
                : Optional.empty();
          }
        });
  }

  /**
   * The diff, reading the lines added since each prior round from the comparison of that round's
   * head with the current head, as a review does.
   *
   * @param patchSince the file's patch in the comparison with each round head
   */
  private static DiffLineResolver diffComparing(Map<String, String> patchSince) {
    var prClient = mock(GitHubPullRequestClient.class);
    patchSince.forEach(
        (roundHead, patch) ->
            when(prClient.compareCommits(
                    anyString(), anyString(), eq("o"), eq("r"), eq(roundHead), eq(HEAD)))
                .thenReturn(
                    new CompareResponse(
                        1,
                        List.of(
                            FileDiff.builder(FILE)
                                .status("modified")
                                .additions(1)
                                .changes(1)
                                .patch(patch)
                                .build()),
                        "ahead")));
    return new DiffLineResolver(
        Map.of(FILE, PATCH),
        List.of(),
        DiffLineResolver.HeadFiles.NONE,
        RoundFileChanges.of(
            prClient,
            "auth",
            "o",
            "r",
            HEAD,
            new RoundFileChanges.Rounds(List.of(NEWEST_HEAD, RAISING_HEAD), 2)));
  }

  private static ReviewResponse.PreviousFindingStatus status(String status, String key) {
    return new ReviewResponse.PreviousFindingStatus(1, status, "note", key);
  }

  private static String key(ReviewResponse.Finding finding) {
    return SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title());
  }

  private static List<String> json(ReviewResponse round) throws JacksonException {
    return List.of(TestMappers.strict().writeValueAsString(round));
  }

  private static ReviewResponse.Finding finding(int line, String title, String quote) {
    return ReviewResponse.Finding.builder()
        .risk("medium")
        .confidence("high")
        .file(FILE)
        .line(line)
        .title(title)
        .description(
            "Calls on a changed file's added lines are attributed to candidate files, so a candidate"
                + " inherits members the changed code never called on it and its excerpt is clipped"
                + " to unrelated declarations.")
        .suggestionOld(quote)
        .build();
  }

  private static GitHubReviewClient.PullRequestComment comment(
      long id, Long inReplyTo, String body, String author) {
    return GitHubReviewClient.PullRequestComment.builder(id)
        .inReplyToId(inReplyTo)
        .path(FILE)
        .body(body)
        .user(new GitHubReviewClient.ReviewResponse.User(author))
        .authorAssociation("MEMBER")
        .build();
  }
}
