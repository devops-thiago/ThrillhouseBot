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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import jakarta.ws.rs.WebApplicationException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

/**
 * #1433 review: the manifest's {@code thread} follows the rules the review posts by, so a consumer
 * is not sent to reply on a thread the round never opens.
 */
class FindingsManifestThreadTest {

  private static final Pattern LINE =
      Pattern.compile("^<!-- thrillhousebot:findings v=1 (.*) -->$", Pattern.MULTILINE);
  private static final String PATCH = "@@ -1,2 +1,3 @@\n a\n+b\n+c\n";
  private static final String LONG_PATCH = "@@ -1,2 +1,6 @@\n a\n+b\n+c\n+d\n+e\n+f\n";
  private static final long SUMMARY_ID = 77L;

  /** A pull request that carries no thread from an earlier round. */
  private static final Function<Finding, ManifestThreads.Presence> NO_EARLIER_THREAD =
      finding -> ManifestThreads.Presence.ABSENT;

  private final GitHubCommentClient commentClient = mock(GitHubCommentClient.class);
  private final GitHubReviewClient reviewClient = mock(GitHubReviewClient.class);
  private final ReviewThreadService threadService = mock(ReviewThreadService.class);
  private final SuggestionFormatter suggestionFormatter = mock(SuggestionFormatter.class);
  private final ThrillhouseConfig.ReviewConfig reviewConfig =
      mock(ThrillhouseConfig.ReviewConfig.class);
  private final ReviewPublisher publisher;

  FindingsManifestThreadTest() {
    var config = mock(ThrillhouseConfig.class);
    when(config.review()).thenReturn(reviewConfig);
    when(reviewConfig.maxReviewComments()).thenReturn(2);
    var githubConfig = mock(ThrillhouseConfig.GitHubConfig.class);
    when(config.github()).thenReturn(githubConfig);
    when(githubConfig.writeRetryBudget()).thenReturn(Duration.ofMinutes(5));
    when(suggestionFormatter.formatReviewComment(any(), anyBoolean(), anyInt()))
        .thenAnswer(call -> "finding " + call.<Finding>getArgument(0).line());
    when(commentClient.createComment(any(), any(), any(), any(), anyInt(), any()))
        .thenReturn(new GitHubCommentClient.CommentResponse(SUMMARY_ID, "u"));
    publisher =
        new ReviewPublisher(
            reviewClient,
            commentClient,
            threadService,
            suggestionFormatter,
            mock(FollowUpAnalyzer.class),
            mock(PrLabeler.class),
            config,
            BotIdentity.of("thrillhousebot"),
            new PendingReviewGuard(),
            new StrandedThreads(
                reviewClient, BotIdentity.of("thrillhousebot"), new WithdrawalTiming()));
  }

  private static Finding finding(RiskLevel risk, Confidence confidence, String file, int line) {
    return new Finding(risk, confidence, file, line, "T" + line, "d", null, null);
  }

  private static ReviewResult result(List<Finding> findings, List<Finding> openPrevious) {
    return result(findings, openPrevious, true);
  }

  private static ReviewResult result(
      List<Finding> findings, List<Finding> openPrevious, boolean firstReview) {
    return ReviewResult.builder(
            findings,
            new ReviewResult.Verdict(
                ReviewState.COMMENT, false, ReviewResult.CheckRunSettings.DEFAULT))
        .firstReview(firstReview)
        .summaryMarkdown("summary")
        .openPreviousFindings(openPrevious)
        .build();
  }

  /** {@code thread} by entry line, on a pull request that carries {@code inlineComments}. */
  private Map<Integer, Boolean> threads(
      ReviewResult result,
      DiffLineResolver resolver,
      List<GitHubReviewClient.PullRequestComment> inlineComments)
      throws Exception {
    publisher.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth",
            "o",
            "r",
            1,
            result,
            false,
            null,
            resolver,
            null,
            List.of(),
            new InlineComments(inlineComments, true)));
    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    var matcher = LINE.matcher(body.getValue().body());
    assertTrue(matcher.find(), body.getValue().body());
    var byLine = new HashMap<Integer, Boolean>();
    for (JsonNode entry : TestMappers.strict().readTree(matcher.group(1))) {
      byLine.put(entry.get("line").asInt(), entry.get("thread").asBoolean());
    }
    return byLine;
  }

  @Test
  void onlyInlineFindingsOnAChangedFileWithinTheCapExpectAThread() throws Exception {
    var changed = new DiffLineResolver(Map.of("src/A.java", PATCH));
    var threads =
        threads(
            result(
                List.of(
                    finding(RiskLevel.HIGH, Confidence.HIGH, "src/Other.java", 1),
                    finding(RiskLevel.HIGH, Confidence.HIGH, "src/A.java", 2),
                    finding(RiskLevel.MEDIUM, Confidence.LOW, "src/A.java", 3),
                    finding(RiskLevel.HIGH, Confidence.HIGH, "src/A.java", 4),
                    finding(RiskLevel.HIGH, Confidence.HIGH, "src/A.java", 5)),
                List.of(
                    finding(RiskLevel.HIGH, Confidence.HIGH, "src/Gone.java", 9),
                    finding(RiskLevel.HIGH, Confidence.HIGH, "src/Gone.java", 10))),
            changed,
            List.of(
                GitHubReviewClient.PullRequestComment.builder(900L)
                    .path("src/Gone.java")
                    .body("**HIGH — T9**\n\nd")
                    .user(new GitHubReviewClient.ReviewResponse.User("thrillhousebot"))
                    .build()));

    assertEquals(
        Map.of(1, false, 2, true, 3, false, 4, true, 5, false, 9, true, 10, false),
        threads,
        "outside the diff, listed only and past the cap of two expect no thread; a carried"
            + " finding has one when the pull request carries its thread, whatever its grade");
  }

  private static final Function<Finding, ManifestThreads.Presence> THREADS_UNREAD =
      finding -> ManifestThreads.Presence.UNKNOWN;

  /**
   * The entries as tag v0.9.3 wrote them for these two findings, the first with a thread and the
   * second without, in the summary the publisher posts: when every thread is known, the entries are
   * the released ones byte for byte, so a reader written for them reads them unchanged. (The header
   * is not compared: it may name the reviewed commit, which that release did not.)
   */
  @Test
  void theEntriesOfAPostedManifestWhoseThreadsAreKnownAreTheReleasedEntriesByteForByte() {
    var threaded = finding(RiskLevel.HIGH, Confidence.HIGH, "src/A.java", 2);
    var listed = finding(RiskLevel.MEDIUM, Confidence.LOW, "src/A.java", 3);

    publisher.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth",
            "o",
            "r",
            1,
            result(List.of(threaded), List.of(listed)),
            false,
            null,
            new DiffLineResolver(Map.of("src/A.java", PATCH)),
            "0a1b2c3d",
            List.of(),
            InlineComments.NONE));

    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    var posted =
        Pattern.compile(
                "^<!-- thrillhousebot:findings v=1 head=0a1b2c3d (.*) -->$", Pattern.MULTILINE)
            .matcher(body.getValue().body());
    assertTrue(posted.find(), body.getValue().body());
    assertEquals(
        "[{\"key\":\""
            + ManifestThreads.manifestKey(threaded)
            + "\",\"file\":\"src/A.java\",\"line\":2,\"risk\":\"high\",\"confidence\":\"high\","
            + "\"status\":\"open\",\"thread\":true,\"hasSuggestion\":false,\"carried\":false},"
            + "{\"key\":\""
            + ManifestThreads.manifestKey(listed)
            + "\",\"file\":\"src/A.java\",\"line\":3,\"risk\":\"medium\",\"confidence\":\"low\","
            + "\"status\":\"open\",\"thread\":false,\"hasSuggestion\":false,\"carried\":true}]",
        posted.group(1));
  }

  /**
   * {@code thread} is a boolean in every entry, true only for a thread that was found. An entry
   * whose thread could not be told says so in a member of its own, {@code threadRead}, written last
   * and only then, which a reader of the released form passes over.
   */
  @Test
  void anEntryWhoseThreadCouldNotBeToldKeepsABooleanThreadAndSaysTheReadWasNotComplete()
      throws Exception {
    var carried = finding(RiskLevel.HIGH, Confidence.HIGH, "src/A.java", 2);
    var state =
        PrSummaryGenerator.currentState(
            result(List.of(), List.of(carried)), BlockingStrictness.BALANCED);

    var known = FindingsManifest.collect(state, NO_EARLIER_THREAD).entries();
    var unknown = FindingsManifest.collect(state, THREADS_UNREAD).entries();

    assertFalse(known.contains("threadRead"), known);
    assertEquals(known.replace("}]", ",\"threadRead\":false}]"), unknown);
    var entry = TestMappers.strict().readTree(unknown).get(0);
    assertTrue(entry.get("thread").isBoolean(), unknown);
    assertFalse(entry.get("thread").asBoolean(), unknown);
    assertFalse(entry.get("threadRead").asBoolean(), unknown);
  }

  private static Map<Integer, Boolean> threadsIn(String manifestOrBody, boolean wholeLine)
      throws Exception {
    var entries = manifestOrBody;
    if (wholeLine) {
      var matcher = LINE.matcher(manifestOrBody);
      assertTrue(matcher.find(), manifestOrBody);
      entries = matcher.group(1);
    }
    var byLine = new HashMap<Integer, Boolean>();
    for (JsonNode entry : TestMappers.strict().readTree(entries)) {
      byLine.put(entry.get("line").asInt(), entry.get("thread").asBoolean());
    }
    return byLine;
  }

  private static ReviewResult threeOnTheChangedFile() {
    return result(
        List.of(
            finding(RiskLevel.HIGH, Confidence.HIGH, "src/A.java", 2),
            finding(RiskLevel.HIGH, Confidence.HIGH, "src/A.java", 4),
            finding(RiskLevel.HIGH, Confidence.HIGH, "src/A.java", 5)),
        List.of());
  }

  /** Publishes the summary, then has the conversation return it as the bot's comment. */
  private String publishedSummary(ReviewResult result, DiffLineResolver resolver) {
    publisher.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth",
            "o",
            "r",
            1,
            result,
            false,
            null,
            resolver,
            null,
            List.of(),
            InlineComments.NONE));
    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    summaryOnThePullRequest(body.getValue().body());
    return body.getValue().body();
  }

  private void summaryOnThePullRequest(String body) {
    summaryOnThePullRequest(SUMMARY_ID, body);
  }

  private void summaryOnThePullRequest(long id, String body) {
    when(commentClient.listComments(anyString(), anyString(), eq("o"), eq("r"), eq(1)))
        .thenReturn(
            List.of(
                IssueComments.of(
                    id, body, new GitHubReviewClient.ReviewResponse.User("thrillhousebot"))));
  }

  private static ReviewResult followUpOnTheChangedFile() {
    return result(threeOnTheChangedFile().findings(), List.of(), false);
  }

  private void publish(ReviewResult result, DiffLineResolver resolver) {
    publisher.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth",
            "o",
            "r",
            1,
            result,
            false,
            null,
            resolver,
            null,
            List.of(),
            InlineComments.NONE));
  }

  /** The bodies written to the comment {@code id}, oldest first. */
  private List<String> editsOf(long id, int count) {
    var edit = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient, times(count))
        .updateComment(anyString(), anyString(), eq("o"), eq("r"), eq(id), edit.capture());
    return edit.getAllValues().stream()
        .map(GitHubCommentClient.CreateCommentRequest::body)
        .toList();
  }

  /** GitHub refuses every route of the finding on {@code line}. */
  private void refuseTheFindingOn(int line) {
    when(reviewClient.createPullRequestComment(
            any(),
            any(),
            any(),
            any(),
            anyInt(),
            argThat(comment -> comment != null && comment.body().contains("finding " + line))))
        .thenThrow(new WebApplicationException(422));
  }

  private ManifestThreads.PostedThreads post(ReviewResult result, DiffLineResolver resolver) {
    return publisher.postReview(
        ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
            .auth("auth")
            .commitSha("sha")
            .result(result)
            .lineResolver(resolver)
            .summaryPosted(true)
            .build());
  }

  private String editedSummary() {
    var edit = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .updateComment(anyString(), anyString(), eq("o"), eq("r"), eq(SUMMARY_ID), edit.capture());
    return edit.getValue().body();
  }

  /**
   * A changed file's path is posted as it is written, and a path can hold a run of combining marks
   * longer than a comment's text keeps when it is read. The summary read back is compared with, and
   * written back from, the text GitHub holds: read with its runs cut, the manifest line was not
   * found in it and a refused thread was never corrected.
   */
  @Test
  void aManifestNamingAFileWithALongRunOfMarksIsStillCorrected() throws Exception {
    var file = "src/A" + "\u0301".repeat(CombiningMarks.MAX_RUN + 10) + ".java";
    var resolver = new DiffLineResolver(Map.of(file, LONG_PATCH));
    var result =
        result(
            List.of(
                finding(RiskLevel.HIGH, Confidence.HIGH, file, 2),
                finding(RiskLevel.HIGH, Confidence.HIGH, file, 4),
                finding(RiskLevel.HIGH, Confidence.HIGH, file, 5)),
            List.of());
    var summary = publishedSummary(result, resolver);
    assertTrue(summary.contains(file), summary);
    refuseTheFindingOn(2);

    post(result, resolver);

    var edited = editedSummary();
    assertEquals(Map.of(2, false, 4, true, 5, true), threadsIn(edited, true));
    assertEquals(
        LINE.matcher(summary).replaceAll(""),
        LINE.matcher(edited).replaceAll(""),
        "only the manifest line changes, and the path is written back as it was posted");
  }

  @Test
  void aCorrectedManifestStillNamesTheReviewedCommit() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    var result = threeOnTheChangedFile();
    publisher.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth",
            "o",
            "r",
            1,
            result,
            false,
            null,
            resolver,
            "abc123",
            List.of(),
            InlineComments.NONE));
    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    summaryOnThePullRequest(body.getValue().body());
    refuseTheFindingOn(2);

    publisher.postReview(
        ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
            .auth("auth")
            .commitSha("abc123")
            .result(result)
            .lineResolver(resolver)
            .summaryPosted(true)
            .build());

    var edited = editedSummary();
    assertNotEquals(body.getValue().body(), edited);
    assertTrue(edited.contains("<!-- thrillhousebot:findings v=1 head=abc123 ["), edited);
  }

  // #1465 review: a refused post frees a cap slot, so the threads opened differ from the ones the
  // summary announced; the manifest is corrected once the review has posted.
  @Test
  void aRefusedThreadIsCorrectedInTheManifestAfterTheReviewPosts() throws Exception {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    var result = threeOnTheChangedFile();
    var summary = publishedSummary(result, resolver);
    assertEquals(Map.of(2, true, 4, true, 5, false), threadsIn(summary, true));
    refuseTheFindingOn(2);

    var posted = post(result, resolver);

    var edited = editedSummary();
    assertEquals(Map.of(2, false, 4, true, 5, true), threadsIn(edited, true));
    assertEquals(
        LINE.matcher(summary).replaceAll(""),
        LINE.matcher(edited).replaceAll(""),
        "only the manifest line changes");
    assertEquals(
        Map.of(2, false, 4, true, 5, true),
        threadsIn(
            ManifestThreads.openFindings(
                    result, posted, BlockingStrictness.BALANCED, NO_EARLIER_THREAD)
                .entries(),
            false));
  }

  // The correction compares the line the summary wrote, which is rendered from scrubbed findings,
  // so a title the scrubber rewrites (#918) must not keep the edit from finding that line.
  @Test
  void aRefusedThreadIsCorrectedWhenTheScrubberRewroteAFindingTitle() throws Exception {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    var result =
        result(
            List.of(
                labelled(2, "Comment-contradiction (dimension 4)"),
                labelled(4, "Stale cache (dimension 5)"),
                labelled(5, "Unbounded loop (dimension 1)")),
            List.of());
    assertNotEquals(
        manifestKeys(PrSummaryGenerator.currentState(result, BlockingStrictness.BALANCED)),
        manifestKeys(
            PrSummaryGenerator.currentState(
                PromptLabelScrubber.scrub(result), BlockingStrictness.BALANCED)),
        "the scrubber changes the keys of this round");
    var summary = publishedSummary(result, resolver);
    assertEquals(Map.of(2, true, 4, true, 5, false), threadsIn(summary, true));
    refuseTheFindingOn(2);

    var posted = post(result, resolver);

    var edited = editedSummary();
    assertEquals(Map.of(2, false, 4, true, 5, true), threadsIn(edited, true));
    assertEquals(keysIn(summary), keysIn(edited), "the edit keeps the keys the summary wrote");
    assertEquals(
        keysIn(summary),
        keysOf(
            ManifestThreads.openFindings(
                    result, posted, BlockingStrictness.BALANCED, NO_EARLIER_THREAD)
                .entries()),
        "the notification lists the same keys");
  }

  private static Finding labelled(int line, String title) {
    return new Finding(RiskLevel.HIGH, Confidence.HIGH, "src/A.java", line, title, "d", null, null);
  }

  private static List<String> manifestKeys(PrSummaryGenerator.CurrentState state) throws Exception {
    return keysIn(
        FindingsManifest.render(
            state, finding -> ManifestThreads.Presence.of(finding.postsInline())));
  }

  private static List<String> keysIn(String body) throws Exception {
    var matcher = LINE.matcher(body);
    assertTrue(matcher.find(), body);
    return keysOf(matcher.group(1));
  }

  private static List<String> keysOf(String entries) throws Exception {
    var keys = new ArrayList<String>();
    for (JsonNode entry : TestMappers.strict().readTree(entries)) {
      keys.add(entry.get("key").asString());
    }
    return keys;
  }

  @Test
  void aRoundWhoseThreadsLandedAsAnnouncedReadsAndEditsNothingMore() throws Exception {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    var result = threeOnTheChangedFile();
    publishedSummary(result, resolver);

    var posted = post(result, resolver);

    verify(commentClient, never()).listComments(any(), any(), any(), any(), anyInt());
    verify(commentClient, never()).updateComment(any(), any(), any(), any(), anyLong(), any());
    assertEquals(
        Map.of(2, true, 4, true, 5, false),
        threadsIn(
            ManifestThreads.openFindings(
                    result, posted, BlockingStrictness.BALANCED, NO_EARLIER_THREAD)
                .entries(),
            false));
  }

  @Test
  void aSummaryThatNoLongerCarriesTheAnnouncedManifestIsLeftAlone() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    var result = threeOnTheChangedFile();
    publishedSummary(result, resolver);
    summaryOnThePullRequest(
        PrSummaryGenerator.SUMMARY_MARKER + "\n<!-- thrillhousebot:findings v=1 [] -->\nnewer");
    refuseTheFindingOn(2);

    post(result, resolver);

    verify(commentClient, never()).updateComment(any(), any(), any(), any(), anyLong(), any());
  }

  // #1526 review: the line alone does not say whose summary it is. A re-run over an unchanged
  // pull request renders the same line, so when its own summary is not written the newest summary
  // is the earlier run's, and that one opened the threads it lists.
  @Test
  void anEarlierRunsSummaryCarryingTheSameLineIsLeftAloneWhenThisRoundsWasNotWritten()
      throws Exception {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    var result = threeOnTheChangedFile();
    publishedSummary(result, resolver);
    when(commentClient.createComment(any(), any(), any(), any(), anyInt(), any()))
        .thenThrow(new WebApplicationException(502));
    assertThrows(WebApplicationException.class, () -> publish(result, resolver));
    refuseTheFindingOn(2);

    var posted = post(result, resolver);

    verify(commentClient, never()).updateComment(any(), any(), any(), any(), anyLong(), any());
    assertEquals(
        Map.of(2, false, 4, true, 5, true),
        threadsIn(
            ManifestThreads.openFindings(
                    result, posted, BlockingStrictness.BALANCED, NO_EARLIER_THREAD)
                .entries(),
            false));
  }

  @Test
  void aRoundWithABlankSummaryEditsNoEarlierSummary() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    var result = threeOnTheChangedFile();
    publishedSummary(result, resolver);
    var blank =
        ReviewResult.builder(
                result.findings(),
                new ReviewResult.Verdict(
                    ReviewState.COMMENT, false, ReviewResult.CheckRunSettings.DEFAULT))
            .firstReview(true)
            .summaryMarkdown(" ")
            .build();
    publish(blank, resolver);
    refuseTheFindingOn(2);

    post(blank, resolver);

    verify(commentClient, never()).updateComment(any(), any(), any(), any(), anyLong(), any());
  }

  @Test
  void aSummaryPostThatReportsNoCommentLeavesTheManifestAsAnnounced() {
    when(commentClient.createComment(any(), any(), any(), any(), anyInt(), any())).thenReturn(null);
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    var result = threeOnTheChangedFile();
    publishedSummary(result, resolver);
    refuseTheFindingOn(2);

    post(result, resolver);

    verify(commentClient, never()).updateComment(any(), any(), any(), any(), anyLong(), any());
  }

  @Test
  void aNewerSummaryCarryingTheSameLineIsLeftAlone() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    var result = threeOnTheChangedFile();
    var summary = publishedSummary(result, resolver);
    summaryOnThePullRequest(SUMMARY_ID + 1, summary);
    refuseTheFindingOn(2);

    post(result, resolver);

    verify(commentClient, never()).updateComment(any(), any(), any(), any(), anyLong(), any());
  }

  // The id is the running round's only: once its review has posted, a later review post that
  // wrote no summary of its own has nothing to edit.
  // A round can end between its summary and its review. The summary it wrote is then no round's,
  // and nothing is kept of it for a later post to act on.
  @Test
  void aRoundThatEndedBeforeItsReviewPostedLeavesNoSummaryForALaterPostToEdit() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    var result = threeOnTheChangedFile();
    publishedSummary(result, resolver);
    publisher.roundEnded("o", "r", 1);
    refuseTheFindingOn(2);

    post(result, resolver);

    verify(commentClient, never()).updateComment(any(), any(), any(), any(), anyLong(), any());
  }

  @Test
  void theEndOfAnotherPullRequestsRoundLeavesThisRoundsSummaryToBeCorrected() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    var result = threeOnTheChangedFile();
    var summary = publishedSummary(result, resolver);
    publisher.roundEnded("o", "r", 2);
    publisher.roundEnded("o", "other", 1);
    refuseTheFindingOn(2);

    post(result, resolver);

    assertNotEquals(summary, editedSummary());
  }

  @Test
  void aReviewPostedWithoutItsOwnSummaryEditsNothing() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    var result = threeOnTheChangedFile();
    publishedSummary(result, resolver);
    post(result, resolver);
    refuseTheFindingOn(2);

    post(result, resolver);

    verify(commentClient, never()).updateComment(any(), any(), any(), any(), anyLong(), any());
  }

  @Test
  void aSummaryEditedInPlaceIsTheOneCorrected() throws Exception {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    var result = followUpOnTheChangedFile();
    summaryOnThePullRequest(PrSummaryGenerator.SUMMARY_MARKER + "\nolder");
    publish(result, resolver);
    summaryOnThePullRequest(editsOf(SUMMARY_ID, 1).get(0));
    refuseTheFindingOn(2);

    post(result, resolver);

    var edits = editsOf(SUMMARY_ID, 2);
    assertEquals(Map.of(2, true, 4, true, 5, false), threadsIn(edits.get(0), true));
    assertEquals(Map.of(2, false, 4, true, 5, true), threadsIn(edits.get(1), true));
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void aSummaryThatWasAlreadyCurrentIsTheOneCorrected() throws Exception {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    publishedSummary(threeOnTheChangedFile(), resolver);
    var result = followUpOnTheChangedFile();
    publish(result, resolver);
    verify(commentClient, never()).updateComment(any(), any(), any(), any(), anyLong(), any());
    refuseTheFindingOn(2);

    post(result, resolver);

    assertEquals(Map.of(2, false, 4, true, 5, true), threadsIn(editedSummary(), true));
  }

  @Test
  void aSummaryPostedBecauseNoneWasFoundIsTheOneCorrected() throws Exception {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    var result = followUpOnTheChangedFile();
    publishedSummary(result, resolver);
    refuseTheFindingOn(2);

    post(result, resolver);

    assertEquals(Map.of(2, false, 4, true, 5, true), threadsIn(editedSummary(), true));
  }

  // A failed in-place edit posts the summary as a new comment: that comment is the round's, not
  // the one the edit failed on.
  @Test
  void aSummaryRepostedAfterAFailedEditIsTheOneCorrected() throws Exception {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    var result = followUpOnTheChangedFile();
    var reposted = SUMMARY_ID + 1;
    summaryOnThePullRequest(PrSummaryGenerator.SUMMARY_MARKER + "\nolder");
    // A refusal, such as the 404 of a comment deleted since it was read; a 5xx posts nothing new.
    when(commentClient.updateComment(any(), any(), any(), any(), eq(SUMMARY_ID), any()))
        .thenThrow(new WebApplicationException(404));
    when(commentClient.createComment(any(), any(), any(), any(), anyInt(), any()))
        .thenReturn(new GitHubCommentClient.CommentResponse(reposted, "u"));
    publish(result, resolver);
    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    summaryOnThePullRequest(reposted, body.getValue().body());
    refuseTheFindingOn(2);

    post(result, resolver);

    assertEquals(Map.of(2, false, 4, true, 5, true), threadsIn(editsOf(reposted, 1).get(0), true));
  }

  @Test
  void aPullRequestWithNoSummaryCommentIsLeftAlone() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    refuseTheFindingOn(2);

    post(threeOnTheChangedFile(), resolver);

    verify(commentClient, never()).updateComment(any(), any(), any(), any(), anyLong(), any());
  }

  /**
   * #1799: an edit of the summary that GitHub fails with a 5xx leaves the round holding no summary
   * comment, so the manifest of a comment this round did not write is not corrected either.
   */
  @Test
  void aSummaryEditGitHubFailedLeavesNoCommentForTheManifestToCorrect() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    publishedSummary(threeOnTheChangedFile(), resolver);
    summaryOnThePullRequest(PrSummaryGenerator.SUMMARY_MARKER + "\nolder");
    var followUp = followUpOnTheChangedFile();
    when(commentClient.updateComment(any(), any(), any(), any(), anyLong(), any()))
        .thenThrow(new WebApplicationException(503));
    assertThrows(WebApplicationException.class, () -> publish(followUp, resolver));
    refuseTheFindingOn(2);

    post(followUp, resolver);

    // One edit, the summary's, which failed; none by the manifest, and no second summary.
    verify(commentClient, times(1)).updateComment(any(), any(), any(), any(), anyLong(), any());
    verify(commentClient, times(1)).createComment(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void aFailedManifestEditCostsNothingElse() throws Exception {
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    var result = threeOnTheChangedFile();
    publishedSummary(result, resolver);
    refuseTheFindingOn(2);
    when(commentClient.updateComment(any(), any(), any(), any(), anyLong(), any()))
        .thenThrow(new WebApplicationException(502));

    var posted = post(result, resolver);

    // The summary was created once, by publishSummary; the failed edit posts no second one.
    verify(commentClient).createComment(any(), any(), any(), any(), anyInt(), any());
    assertEquals(
        Map.of(2, false, 4, true, 5, true),
        threadsIn(
            ManifestThreads.openFindings(
                    result, posted, BlockingStrictness.BALANCED, NO_EARLIER_THREAD)
                .entries(),
            false));
  }

  @Test
  void aBatchedReviewThatCouldNotBeSubmittedLeavesNoThread() throws Exception {
    when(reviewConfig.batchedInlineReviewEnabled()).thenReturn(true);
    when(reviewClient.createPendingReview(any(), any(), any(), any(), anyInt(), any()))
        .thenReturn(
            GitHubReviewClient.ReviewResponse.builder(99L)
                .body("")
                .state("PENDING")
                .commitId("sha")
                .nodeId("PRR_node")
                .build());
    when(threadService.addPendingReviewThread(any(), any(), any(), anyInt(), any(), any()))
        .thenReturn("PRRT_1");
    when(reviewClient.submitReview(any(), any(), any(), any(), anyInt(), anyLong(), any()))
        .thenThrow(new WebApplicationException(422));
    var resolver = new DiffLineResolver(Map.of("src/A.java", LONG_PATCH));
    var result = threeOnTheChangedFile();
    publishedSummary(result, resolver);

    var posted = post(result, resolver);

    assertEquals(Map.of(2, false, 4, false, 5, false), threadsIn(editedSummary(), true));
    assertEquals(
        Map.of(2, false, 4, false, 5, false),
        threadsIn(
            ManifestThreads.openFindings(
                    result, posted, BlockingStrictness.BALANCED, NO_EARLIER_THREAD)
                .entries(),
            false));
  }
}
