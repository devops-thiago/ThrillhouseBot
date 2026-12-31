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
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

/**
 * #932: a model finding that quoted a credential is stored with the literal redacted — its anchor
 * included — by the security scan. Across rounds it must behave like any other finding: on an
 * unchanged head it stays open, in the summary's counts and Key Findings; only when the head moves
 * and the line is gone is it superseded. Each round runs the real {@link SecurityScan}, {@link
 * VerdictBuilder}, {@link FollowUpAnalyzer} and {@link PrSummaryGenerator}.
 */
class RedactedSecretAcrossRoundsTest {

  private static final String FILE = "python/marketplace/config.py";

  private static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));

  private static final CiStatusEvaluator.CiEvaluation CI_CLEAR =
      new CiStatusEvaluator.CiEvaluation(List.of(), false);

  private static final String TITLE =
      "Checkout settings module ignores documented runtime configuration";

  private final String value = new FakeCredentials(932).genericSecret(40);

  private final String secretLine = "PAYMENT_API_KEY = \"" + value + "\"";

  private final ObjectMapper mapper = TestMappers.strict();

  private final SecurityScan scan = new SecurityScan(true, false, 3.5, List.of());

  private final VerdictBuilder builder =
      new VerdictBuilder(
          new PrSummaryGenerator(false),
          new FollowUpAnalyzer(mapper),
          BOT,
          BlockingStrictness.BALANCED);

  private final DiffBudgetPlanner.BudgetPlan plan =
      DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();

  /** The head both rounds review when it does not move. */
  private FileDiff head() {
    return added("import os", "", "DEBUG = False", "", secretLine, "TIMEOUT = 30");
  }

  /** The head after a push that reads the key from the environment instead. */
  private static FileDiff movedHead() {
    return added(
        "import os",
        "",
        "DEBUG = False",
        "",
        "PAYMENT_API_KEY = os.environ[\"PAYMENT_API_KEY\"]",
        "TIMEOUT = 30");
  }

  /** The model's own finding on the secret's line, quoting it — a defect the scan does not own. */
  private ReviewResponse.Finding modelFinding() {
    return ReviewResponse.Finding.builder()
        .risk("critical")
        .confidence("high")
        .file(FILE)
        .line(5)
        .title(TITLE)
        .description(
            "Docs promise operators configure PAYMENT_API_KEY through deployment variables;"
                + " config.py hardcodes `"
                + secretLine
                + "` instead.")
        .suggestionOld(secretLine)
        .suggestionNew("PAYMENT_API_KEY = os.environ[\"PAYMENT_API_KEY\"]")
        .build();
  }

  @Test
  void aRedactedModelFindingStaysOpenOnAnUnchangedHeadWhenTheModelReportsIt() throws Exception {
    var first = roundOne();

    var round =
        scan.merge(
            ReviewResponse.builder()
                .previousFindingsStatus(
                    List.of(
                        new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
                .build(),
            scan.scan(List.of(head())),
            first.findings(),
            Set.of());
    // Even with no head comparison to lean on, the redacted anchor is found in the diff.
    var result = builder.build(context(List.of(first), head(), false), round, CI_CLEAR, plan);

    assertStillOpen(result);
  }

  @Test
  void aRedactedModelFindingTheModelOmitsIsHeldByTheBackstopOnAnUnchangedHead() throws Exception {
    var first = roundOne();

    var round =
        scan.merge(
            ReviewResponse.builder().build(),
            scan.scan(List.of(head())),
            first.findings(),
            Set.of());
    var result = builder.build(context(List.of(first), head(), true), round, CI_CLEAR, plan);

    assertStillOpen(result);
  }

  @Test
  void aFindingWhoseAnchorCannotBeLocatedIsNeverSupersededOnAnUnchangedHead() throws Exception {
    // A quote that does not match the diff at all (drifted, or mangled beyond the redacted form):
    // on the head its round reviewed it still cannot have left the diff.
    var stored = roundOne();
    var unlocatable = stored.findings().get(0);
    var drifted =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk(unlocatable.risk())
                        .confidence(unlocatable.confidence())
                        .file(unlocatable.file())
                        .line(unlocatable.line())
                        .title(unlocatable.title())
                        .description(unlocatable.description())
                        .suggestionOld("PAYMENT_KEY = settings.get(\"key\")")
                        .suggestionNew(unlocatable.suggestionNew())
                        .build(),
                    stored.findings().get(1)))
            .build();
    var reported =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
            .build();
    var omitted = ReviewResponse.builder().build();

    for (var round : List.of(reported, omitted)) {
      var unchanged = builder.build(context(List.of(drifted), head(), true), round, CI_CLEAR, plan);
      assertFalse(unchanged.hasSupersededPrevious(), "nothing is superseded on an unchanged head");
      assertTrue(
          unchanged.openPreviousFindings().stream().anyMatch(f -> TITLE.equals(f.title())),
          "the finding stays open");

      // The same round on a head that moved does supersede it: the guard is keyed on the head.
      var moved = builder.build(context(List.of(drifted), head(), false), round, CI_CLEAR, plan);
      assertTrue(moved.hasSupersededPrevious());
    }
  }

  /**
   * The push replaces the secret with exactly the environment lookup the finding suggested, so once
   * its line is gone the finding is resolved by its own replacement, not superseded (#1319).
   */
  @Test
  void aRedactedModelFindingIsResolvedOnceTheHeadMovesAndItsSuggestedReplacementLands()
      throws Exception {
    var first = roundOne();

    var round =
        scan.merge(
            ReviewResponse.builder()
                .previousFindingsStatus(
                    List.of(
                        new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
                .build(),
            scan.scan(List.of(movedHead())),
            first.findings(),
            Set.of());
    var result = builder.build(context(List.of(first), movedHead(), false), round, CI_CLEAR, plan);
    var body = summary(result);

    assertFalse(result.hasSupersededPrevious());
    assertFalse(body.contains("Superseded"), body);
    assertEquals(FollowUpAnalyzer.REPLACEMENT_LANDED_NOTE, result.previousStatuses().get(0).note());
    // The model's finding, by its replacement, and the scan's own finding, no longer detected.
    assertTrue(body.contains("| ✅ Resolved | 2 |"), body);
    assertTrue(body.contains("| 🔴 Critical | 0 |"), body);
    assertFalse(body.contains(TITLE), body);
  }

  /**
   * Round one: the model's finding quotes the secret; the scan raises its own on the same line and
   * scrubs the literal out of the model's. Returns the response as persisted.
   */
  private ReviewResponse roundOne() throws Exception {
    var stored =
        scan.merge(
            ReviewResponse.builder().findings(List.of(modelFinding())).build(),
            scan.scan(List.of(head())),
            List.of(),
            Set.of());
    assertEquals(2, stored.findings().size(), "a different defect on the line is kept");
    var model = stored.findings().get(0);
    assertEquals(TITLE, model.title());
    assertTrue(model.suggestionOld().contains("[redacted: "), model.suggestionOld());
    var persisted = mapper.writeValueAsString(stored);
    assertFalse(persisted.contains(value.substring(4)), "the literal is never stored");
    return mapper.readValue(persisted, ReviewResponse.class);
  }

  private void assertStillOpen(ReviewResult result) {
    assertFalse(result.hasSupersededPrevious(), "nothing is superseded on an unchanged head");
    assertTrue(
        result.openPreviousFindings().stream().anyMatch(f -> TITLE.equals(f.title())),
        "the redacted finding is still open");
    var body = summary(result);
    assertFalse(body.contains("Superseded"), body);
    assertTrue(body.contains("| 🔴 Critical | 1 |"), body);
    assertTrue(body.contains("| 🟠 High | 1 |"), "the scan's own finding is still open: " + body);
    var keyFindings = body.substring(body.indexOf("### Key Findings"));
    assertTrue(keyFindings.contains(TITLE), body);
    assertFalse(body.contains(value.substring(4)), "the literal never reaches the summary");
  }

  private String summary(ReviewResult result) {
    var commentClient = mock(GitHubCommentClient.class);
    var config = mock(ThrillhouseConfig.class, RETURNS_DEEP_STUBS);
    when(config.review().maxReviewComments()).thenReturn(10);
    var publisher =
        new ReviewPublisher(
            mock(GitHubReviewClient.class),
            commentClient,
            mock(ReviewThreadService.class),
            mock(SuggestionFormatter.class),
            mock(FollowUpAnalyzer.class),
            mock(PrLabeler.class),
            config,
            BOT,
            new PendingReviewGuard(),
            new StrandedThreads(mock(GitHubReviewClient.class), BOT, new WithdrawalTiming()));
    assertTrue(
        publisher.publishSummary(SummaryRequests.of("auth", "o", "r", 1, result, true)).standsIn());
    var captor = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), captor.capture());
    return captor.getValue().body();
  }

  private ReviewContextLoader.ReviewContext context(
      List<ReviewResponse> priorRounds, FileDiff file, boolean headUnchanged) throws Exception {
    var jsons = new ArrayList<String>();
    for (var round : priorRounds) {
      jsons.add(mapper.writeValueAsString(round));
    }
    return ReviewContextLoader.ReviewContext.builder(
            List.of(file), () -> new DiffLineResolver(Map.of(FILE, file.patch())))
        .priorAiResponseJsons(jsons)
        .priorAiResponses(priorRounds)
        .firstVisibleReview(false)
        .hasContext(true)
        .previousAiResponseJson(jsons.get(0))
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .previousRoundHeadUnchanged(headUnchanged)
        .verifiedWriters(KnownWriters.ALL)
        .build();
  }

  private static FileDiff added(String... lines) {
    var sb = new StringBuilder("@@ -0,0 +1," + lines.length + " @@\n");
    for (var line : lines) {
      sb.append('+').append(line).append('\n');
    }
    return FileDiff.builder(FILE)
        .status("added")
        .additions(lines.length)
        .changes(lines.length)
        .patch(sb.toString())
        .build();
  }
}
