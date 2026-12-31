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

import static dev.thiagogonzaga.thrillhousebot.review.FollowUpAnalyzerLearningsTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ReviewLearningService.LearningInput;
import dev.thiagogonzaga.thrillhousebot.review.ReviewLearningService.LearningView;
import dev.thiagogonzaga.thrillhousebot.review.ReviewLearningService.RecordOutcome;
import dev.thiagogonzaga.thrillhousebot.review.ai.PrReviewPrompts;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkiverse.githubapp.GitHubClientProvider;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.kohsuke.github.GHPermissionType;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GitHub;
import org.mockito.ArgumentCaptor;

class ReviewLearningsTest {

  private static final RepoScope SCOPE = new RepoScope(1L, TestScopes.REPOSITORY_ID);

  /** Credential-shaped values built at run time, so no real-format literal sits in the source. */
  private static final FakeCredentials FAKE = new FakeCredentials(38);

  private final ReviewLearningService store = mock(ReviewLearningService.class);
  private final GitHubClientProvider clientProvider = mock(GitHubClientProvider.class);
  private final GitHub gitHub = mock(GitHub.class);
  private final GHRepository repository = mock(GHRepository.class);
  private final FollowUpAnalyzer analyzer = new FollowUpAnalyzer(TestMappers.strict());

  @BeforeEach
  void stubChain() throws Exception {
    lenient().doReturn(gitHub).when(clientProvider).getInstallationClient(anyLong());
    lenient().doReturn(repository).when(gitHub).getRepository(anyString());
  }

  private ReviewLearnings learnings(boolean enabled, int maxItems, int maxChars) {
    return new ReviewLearnings(
        store,
        analyzer,
        BOT_ID,
        clientProvider,
        new ReviewLearnings.Settings(enabled, 100, maxItems, maxChars));
  }

  private ReviewLearnings enabled() {
    return learnings(true, 10, 3000);
  }

  private static LearningView declineOn(long id, String path, String title, long age) {
    return new LearningView(
        id,
        ReviewLearning.KIND_DECLINE,
        title,
        "medium",
        path,
        "The tag is pinned by the release process, not in the file.",
        136,
        "https://github.com/o/r/pull/136#discussion_r" + id,
        "maintainer",
        Instant.parse("2026-09-01T00:00:00Z").minusSeconds(age),
        true,
        null,
        null);
  }

  private static LearningView view(long id, String kind, String path, String text, long age) {
    return new LearningView(
        id,
        kind,
        ReviewLearning.KIND_DECLINE.equals(kind) ? "Title " + id : null,
        ReviewLearning.KIND_DECLINE.equals(kind) ? "medium" : null,
        path,
        text,
        159,
        "https://github.com/o/r/pull/159#discussion_r" + id,
        "maintainer",
        Instant.parse("2026-09-01T00:00:00Z").minusSeconds(age),
        true,
        null,
        null);
  }

  private void writeAccess(String level) throws Exception {
    doReturn(GHPermissionType.valueOf(level.toUpperCase()))
        .when(repository)
        .getPermission(anyString());
  }

  // --- config wiring ---

  @Test
  void theProductionConstructorReadsTheLearningsConfig() {
    var config = mock(ThrillhouseConfig.class, RETURNS_DEEP_STUBS);
    when(config.review().learnings().enabled()).thenReturn(true);
    when(config.review().learnings().maxPerRepo()).thenReturn(7);

    var built = new ReviewLearnings(store, analyzer, BOT_ID, clientProvider, config);

    assertTrue(built.enabled());
    assertEquals(7, built.maxPerRepo());
  }

  // --- recall ---

  @Test
  void configOffInjectsNothingAndNeverReadsTheStore() {
    assertEquals("", learnings(false, 10, 3000).promptSection(SCOPE, "o", "r", List.of("a.java")));
    verifyNoInteractions(store);
  }

  @Test
  void theSectionIsReadForThisInstallationAndRepositoryOnly() {
    when(store.listActive(SCOPE, 100))
        .thenReturn(List.of(view(4, ReviewLearning.KIND_DECLINE, "src/A.java", "flat", 0)));

    var section = enabled().promptSection(SCOPE, "o", "r", List.of("src/A.java"));

    assertEquals(
        "- [L4] Declined finding \"Title 4\" (medium) on src/A.java — @maintainer, PR #159:\n"
            + "  flat",
        section);
    verify(store).listActive(SCOPE, 100);
  }

  @Test
  void aStoreFailureLeavesTheReviewWithoutLearnings() {
    when(store.listActive(any(), anyInt())).thenThrow(new IllegalStateException("db down"));

    assertEquals("", enabled().promptSection(SCOPE, "o", "r", List.of("a.java")));
  }

  @Test
  void relevanceRanksTheChangedFileThenItsDirectoryAndConventionsThenItsType() {
    var sameFile = view(1, ReviewLearning.KIND_DECLINE, "src/review/A.java", "same file", 50);
    var sameDir = view(2, ReviewLearning.KIND_DECLINE, "src/review/B.java", "same dir", 0);
    var convention = view(3, ReviewLearning.KIND_CONVENTION, null, "repo wide", 10);
    var sameType = view(4, ReviewLearning.KIND_DECLINE, "src/other/C.java", "same type", 0);
    var unrelated = view(5, ReviewLearning.KIND_DECLINE, "docs/guide.md", "unrelated", 0);
    var noExtension = view(6, ReviewLearning.KIND_DECLINE, "Makefile", "no ext", 0);
    var blankPath = view(7, ReviewLearning.KIND_CONVENTION, " ", "blank path", 20);

    var chosen =
        ReviewLearnings.select(
            List.of(unrelated, sameType, convention, sameDir, sameFile, noExtension, blankPath),
            List.of("src/review/A.java", "docker/Dockerfile"),
            10,
            10_000);

    assertEquals(
        List.of(1L, 2L, 3L, 7L, 4L), chosen.stream().map(LearningView::id).toList(), "" + chosen);
  }

  @ParameterizedTest(name = "{0} -> \"{1}\"")
  @CsvSource({
    // Container build files, every spelling (#940).
    "docker/Dockerfile, dockerfile",
    "Dockerfile.prod, dockerfile",
    "deploy/prod.Dockerfile, dockerfile",
    "images/Containerfile, dockerfile",
    "a/dockerfile, dockerfile",
    // A documentary extension wins over the name: the file is about the image, not the image.
    "docs/Dockerfile.md, md",
    // Make.
    "Makefile, makefile",
    "tools/GNUmakefile, makefile",
    "build/rules.mk, makefile",
    // Any other extensionless name is its own type.
    "Jenkinsfile, jenkinsfile",
    "ops/Procfile, procfile",
    ".github/CODEOWNERS, codeowners",
    // Extensions, as before.
    "src/A.java, java",
    "README.MD, md",
    "a/.env.local, local",
    // A dotfile with no further dot has no type, as before.
    ".env, ''",
    "a/.gitignore, ''",
    "a/b., ''",
  })
  void everyFileShapeHasItsType(String path, String type) {
    assertEquals(type, ReviewLearnings.typeOf(path));
  }

  @Test
  void aDockerfileDeclineReachesAnotherDockerfileInAnotherDirectoryAtTheTypeRank() {
    var learning = view(51, ReviewLearning.KIND_DECLINE, "java/Dockerfile", "pinned", 0);

    assertEquals(
        1,
        ReviewLearnings.relevance(
            learning,
            Set.of("healthcheck/Dockerfile"),
            Set.of("healthcheck"),
            Set.of("dockerfile")));
  }

  /**
   * ThrillhouseBot-test#147 (#940): three declines of the unpinned-base-image finding on three
   * Dockerfiles, then a pull request adding a fourth in a new directory. All three reach it at the
   * type rank, which is enough to be included.
   */
  @Test
  void theRound11DeclinesReachANewDockerfileInTheReviewPrompt() {
    var title = "Base image pinned to a mutable tag, so builds can change without a commit";
    when(store.listActive(SCOPE, 100))
        .thenReturn(
            List.of(
                declineOn(53, "kotlin/Dockerfile", title, 0),
                declineOn(52, "go/Dockerfile", title, 10),
                declineOn(51, "java/Dockerfile", title, 20)));

    var section = enabled().promptSection(SCOPE, "o", "r", List.of("healthcheck/Dockerfile"));
    var prompt = ReviewPromptAssembler.learningsSection(section);

    for (var id : List.of("[L51]", "[L52]", "[L53]")) {
      assertTrue(prompt.contains(id), id + " missing from:\n" + prompt);
    }
    assertTrue(prompt.contains("Declined finding \"" + title + "\""), prompt);
    assertTrue(prompt.startsWith(PrReviewPrompts.LEARNINGS_REQUEST), prompt);
  }

  @Test
  void aLearningOnADockerfileReachesAReviewOfAnotherDockerfile() {
    when(store.listActive(SCOPE, 100))
        .thenReturn(List.of(view(9, ReviewLearning.KIND_DECLINE, "a/Dockerfile", "pinned", 0)));

    var section = enabled().promptSection(SCOPE, "o", "r", List.of("b/Dockerfile"));

    assertTrue(section.startsWith("- [L9] "), section);
  }

  @Test
  void aDockerfileLearningStaysOutOfADocumentationOnlyChange() {
    when(store.listActive(SCOPE, 100))
        .thenReturn(
            List.of(
                view(9, ReviewLearning.KIND_DECLINE, "a/Dockerfile", "pinned", 0),
                view(10, ReviewLearning.KIND_DECLINE, "b/Dockerfile.prod", "pinned", 0),
                view(11, ReviewLearning.KIND_DECLINE, "Makefile", "phony", 0)));

    var section =
        enabled().promptSection(SCOPE, "o", "r", List.of("docs/guide.md", "c/Dockerfile.md"));

    assertEquals("", section);
  }

  @Test
  void variantSpellingsOfOneFileTypeReachEachOther() {
    var chosen =
        ReviewLearnings.select(
            List.of(
                view(1, ReviewLearning.KIND_DECLINE, "a/Dockerfile.prod", "x", 0),
                view(2, ReviewLearning.KIND_DECLINE, "b/prod.Dockerfile", "x", 1),
                view(3, ReviewLearning.KIND_DECLINE, "c/Containerfile", "x", 2),
                view(4, ReviewLearning.KIND_DECLINE, "d/GNUmakefile", "x", 3),
                view(5, ReviewLearning.KIND_DECLINE, "e/Jenkinsfile", "x", 4),
                view(6, ReviewLearning.KIND_DECLINE, "f/Procfile", "x", 5),
                view(7, ReviewLearning.KIND_DECLINE, ".github/CODEOWNERS", "x", 6),
                view(8, ReviewLearning.KIND_DECLINE, "g/.env", "x", 7)),
            List.of("x/Dockerfile", "y/Makefile", "Jenkinsfile", "docs/CODEOWNERS", "z/.env"),
            10,
            10_000);

    assertEquals(
        List.of(1L, 2L, 3L, 4L, 5L, 7L),
        chosen.stream().map(LearningView::id).toList(),
        "" + chosen);
  }

  @Test
  void noChangedPathsLeavesOnlyConventions() {
    var chosen =
        ReviewLearnings.select(
            List.of(
                view(1, ReviewLearning.KIND_DECLINE, "a/B.java", "x", 0),
                view(2, ReviewLearning.KIND_CONVENTION, null, "y", 0)),
            null,
            10,
            10_000);

    assertEquals(List.of(2L), chosen.stream().map(LearningView::id).toList());
  }

  @Test
  void theCountAndCharacterCapsBoundTheSection() {
    var active = new ArrayList<LearningView>();
    for (long i = 1; i <= 20; i++) {
      active.add(view(i, ReviewLearning.KIND_CONVENTION, null, "rule " + i, i));
    }

    assertEquals(3, ReviewLearnings.select(active, List.of(), 3, 10_000).size());
    var byChars = ReviewLearnings.select(active, List.of(), 50, 200);
    var rendered = ReviewLearnings.render(byChars);
    assertTrue(rendered.length() <= 200, rendered);
    assertFalse(byChars.isEmpty());
  }

  @Test
  void aLongLearningIsSkippedWithoutCrowdingOutShorterOnes() {
    var huge = view(1, ReviewLearning.KIND_CONVENTION, null, "x".repeat(900), 0);
    var small = view(2, ReviewLearning.KIND_CONVENTION, null, "short", 10);

    var chosen = ReviewLearnings.select(List.of(huge, small), List.of(), 10, 300);

    assertEquals(List.of(2L), chosen.stream().map(LearningView::id).toList());
  }

  @Test
  void aStoredCredentialIsNeverReplayed() {
    var leaked = view(1, ReviewLearning.KIND_CONVENTION, null, "use " + FAKE.githubToken(), 0);

    var leakedTitle =
        new LearningView(
            2,
            ReviewLearning.KIND_DECLINE,
            "hardcoded " + FAKE.awsAccessKey(),
            null,
            "a/B.java",
            "fine",
            1,
            "u",
            "m",
            Instant.EPOCH,
            true,
            null,
            null);
    var leakedPath =
        new LearningView(
            3,
            ReviewLearning.KIND_DECLINE,
            "t",
            null,
            "keys/" + FAKE.githubToken() + ".txt",
            "fine",
            1,
            "u",
            "m",
            Instant.EPOCH,
            true,
            null,
            null);

    assertTrue(
        ReviewLearnings.select(
                List.of(leaked, leakedTitle, leakedPath), List.of("a/B.java"), 10, 10_000)
            .isEmpty());
  }

  @Test
  void aConventionAndADeclineWithoutRiskRenderTheirOwnHeads() {
    var convention = view(3, ReviewLearning.KIND_CONVENTION, null, "Prefer records.", 0);
    var riskless =
        new LearningView(
            9,
            ReviewLearning.KIND_DECLINE,
            "t",
            null,
            "a/B.java",
            "why",
            2,
            "u",
            "m",
            Instant.EPOCH,
            true,
            null,
            null);

    assertEquals(
        "- [L3] Convention on the whole repository — @maintainer, PR #159:\n  Prefer records.",
        ReviewLearnings.entry(convention));
    assertEquals(
        "- [L9] Declined finding \"t\" on a/B.java — @m, PR #2:\n  why",
        ReviewLearnings.entry(riskless));
    assertEquals("", ReviewLearnings.render(List.of()));
    var untitled =
        new LearningView(
            8,
            ReviewLearning.KIND_DECLINE,
            null,
            "low",
            "a/B.java",
            "why",
            2,
            "u",
            "m",
            Instant.EPOCH,
            true,
            null,
            null);
    assertEquals(
        "- [L8] Declined an untitled finding (low) on a/B.java — @m, PR #2:\n  why",
        ReviewLearnings.entry(untitled));
    assertTrue(
        ReviewLearnings.entry(
                new LearningView(
                    8,
                    ReviewLearning.KIND_DECLINE,
                    " ",
                    null,
                    null,
                    "why",
                    2,
                    "u",
                    "m",
                    Instant.EPOCH,
                    true,
                    null,
                    null))
            .startsWith("- [L8] Declined an untitled finding on the whole repository"));
  }

  // --- capture ---

  private ReviewLearnings.DeclineCapture capture(
      ReviewResponse.Finding finding,
      String status,
      List<GitHubReviewClient.PullRequestComment> comments,
      String code) {
    return new ReviewLearnings.DeclineCapture(
        "token",
        SCOPE,
        "o",
        "r",
        161,
        List.of(finding),
        List.of(new ReviewResult.PreviousFindingStatus(1, status, "note")),
        comments,
        List.of(),
        KnownWriters.ALL,
        () -> code);
  }

  @Test
  void anUnresolvableRepositoryIsTreatedAsNoAccess() throws Exception {
    doThrow(new IOException("not found")).when(gitHub).getRepository("o/r");

    assertEquals(
        0,
        enabled()
            .captureSurvivingDeclines(
                capture(NESTED, "justified", thread(NESTED, 500L, FLAT_THREADS), PLAIN_DIFF)));
    verify(store, never()).save(any(), anyInt());
  }

  @Test
  void thePr159DeclineBecomesALearningCitingItsThreadReply() throws Exception {
    writeAccess("write");
    when(store.save(any(), anyInt())).thenReturn(RecordOutcome.STORED);

    var stored =
        enabled()
            .captureSurvivingDeclines(
                capture(NESTED, "justified", thread(NESTED, 500L, FLAT_THREADS), PLAIN_DIFF));

    assertEquals(1, stored);
    var input = ArgumentCaptor.forClass(LearningInput.class);
    verify(store).save(input.capture(), eq(100));
    var learning = input.getValue();
    assertEquals(SCOPE, learning.scope());
    assertEquals("o/r", learning.repository());
    assertEquals(ReviewLearning.KIND_DECLINE, learning.kind());
    assertEquals(NESTED_TITLE, learning.findingTitle());
    assertEquals("medium", learning.findingRisk());
    assertEquals(NESTED_FILE, learning.path());
    assertEquals(FLAT_THREADS, learning.text());
    assertEquals(161, learning.sourcePrNumber());
    assertEquals("https://github.com/o/r/pull/161#discussion_r501", learning.sourceUrl());
    assertEquals("maintainer", learning.author());
  }

  @Test
  void anInterruptedCaptureStoresNothing() throws Exception {
    writeAccess("write");

    Thread.currentThread().interrupt();
    try {
      var stored =
          enabled()
              .captureSurvivingDeclines(
                  capture(NESTED, "justified", thread(NESTED, 500L, FLAT_THREADS), PLAIN_DIFF));

      assertEquals(0, stored);
      verify(store, never()).save(any(), anyInt());
    } finally {
      Thread.interrupted();
    }
  }

  /**
   * #958: an earlier round's standing decline carries id 0 and its own thread; it is learned from
   * that thread, about its own finding, and never from the previous round's finding 1.
   */
  @Test
  void anEarlierRoundDeclineIsLearnedFromItsOwnThread() throws Exception {
    writeAccess("write");
    when(store.save(any(), anyInt())).thenReturn(RecordOutcome.STORED);

    var stored =
        enabled()
            .captureSurvivingDeclines(
                new ReviewLearnings.DeclineCapture(
                    "token",
                    SCOPE,
                    "o",
                    "r",
                    161,
                    List.of(RACE),
                    List.of(
                        new ReviewResult.PreviousFindingStatus(
                            FollowUpAnalyzer.EARLIER_ROUND_ID,
                            "justified",
                            "settled",
                            new ReviewResult.EarlierRound(NESTED, 500L))),
                    thread(NESTED, 500L, FLAT_THREADS),
                    List.of(),
                    KnownWriters.ALL,
                    () -> PLAIN_DIFF));

    assertEquals(1, stored);
    var input = ArgumentCaptor.forClass(LearningInput.class);
    verify(store).save(input.capture(), anyInt());
    assertEquals(NESTED_TITLE, input.getValue().findingTitle());
    assertEquals("https://github.com/o/r/pull/161#discussion_r501", input.getValue().sourceUrl());
  }

  /**
   * A capture that names no confirmed writer learns nothing, from the previous round's decline or
   * an earlier round's: the replies on those threads are nobody's decision.
   */
  @Test
  void aCaptureWithNoConfirmedWriterLearnsNothing() {
    var capture =
        new ReviewLearnings.DeclineCapture(
            "token",
            SCOPE,
            "o",
            "r",
            161,
            List.of(NESTED),
            List.of(
                new ReviewResult.PreviousFindingStatus(1, "justified", "n"),
                new ReviewResult.PreviousFindingStatus(
                    FollowUpAnalyzer.EARLIER_ROUND_ID,
                    "justified",
                    "settled",
                    new ReviewResult.EarlierRound(NESTED, 500L))),
            thread(NESTED, 500L, FLAT_THREADS),
            List.of(),
            null,
            () -> PLAIN_DIFF);

    assertSame(VerifiedWriters.none(), capture.verifiedWriters());
    assertEquals(0, enabled().captureSurvivingDeclines(capture));
    verifyNoInteractions(store, clientProvider);
  }

  @Test
  void aConversationDeclineCitesTheIssueComment() throws Exception {
    writeAccess("admin");
    when(store.save(any(), anyInt())).thenReturn(RecordOutcome.STORED);
    var directive =
        "@thrillhousebot declined `"
            + NESTED_FILE
            + ":156` — "
            + NESTED_TITLE
            + "\n\n"
            + FLAT_THREADS;

    enabled()
        .captureSurvivingDeclines(
            new ReviewLearnings.DeclineCapture(
                "token",
                SCOPE,
                "o",
                "r",
                161,
                List.of(NESTED),
                List.of(new ReviewResult.PreviousFindingStatus(1, "justified", "n")),
                List.of(),
                List.of(conversation(902L, directive)),
                KnownWriters.ALL,
                () -> PLAIN_DIFF));

    var input = ArgumentCaptor.forClass(LearningInput.class);
    verify(store).save(input.capture(), anyInt());
    assertEquals("https://github.com/o/r/pull/161#issuecomment-902", input.getValue().sourceUrl());
  }

  @Test
  void thePr160DeclineTheRecheckContradictedIsNeverCaptured() throws Exception {
    // The re-check reopened the finding, so the round's final status is "unresolved".
    writeAccess("write");
    var comments = thread(RACE, 700L, ASYNC_AFTER_ACK);
    var statuses =
        analyzer.recheckDeclines(
            List.of(RACE),
            List.of(new ReviewResponse.PreviousFindingStatus(1, "justified", "declined")),
            comments,
            List.of(),
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);
    assertEquals("unresolved", statuses.get(0).status());

    var stored =
        enabled()
            .captureSurvivingDeclines(
                capture(RACE, statuses.get(0).status(), comments, DISPATCHING_DIFF));

    assertEquals(0, stored);
    verifyNoInteractions(store);
  }

  @Test
  void thePr160DeclineThatStoodThisRoundIsStillNotCaptured() throws Exception {
    writeAccess("write");

    var stored =
        enabled()
            .captureSurvivingDeclines(
                capture(RACE, "justified", thread(RACE, 700L, ASYNC_AFTER_ACK), PLAIN_DIFF));

    assertEquals(0, stored);
    verifyNoInteractions(store);
  }

  @Test
  void aDeclineFromSomeoneWithoutWriteAccessIsNotCaptured() throws Exception {
    writeAccess("read");

    assertEquals(
        0,
        enabled()
            .captureSurvivingDeclines(
                capture(NESTED, "justified", thread(NESTED, 500L, FLAT_THREADS), PLAIN_DIFF)));
    verify(store, never()).save(any(), anyInt());
  }

  @Test
  void aJoinedReasonIsStoredOnlyWhenEveryContributorHoldsWriteAccess() throws Exception {
    var comments = new ArrayList<>(thread(NESTED, 500L, FLAT_THREADS));
    comments.add(comment(502L, 500L, NESTED_FILE, "See the REST docs.", "member", "MEMBER"));
    doReturn(GHPermissionType.WRITE).when(repository).getPermission("maintainer");
    doReturn(GHPermissionType.READ).when(repository).getPermission("member");

    assertEquals(
        0, enabled().captureSurvivingDeclines(capture(NESTED, "justified", comments, PLAIN_DIFF)));
    verify(store, never()).save(any(), anyInt());
  }

  @Test
  void anUnreadablePermissionIsTreatedAsNoAccess() throws Exception {
    doThrow(new IllegalStateException("404")).when(repository).getPermission(anyString());
    assertEquals(
        0,
        enabled()
            .captureSurvivingDeclines(
                capture(NESTED, "justified", thread(NESTED, 500L, FLAT_THREADS), PLAIN_DIFF)));

    reset(repository);
    doReturn(GHPermissionType.UNKNOWN).when(repository).getPermission(anyString());
    assertEquals(
        0,
        enabled()
            .captureSurvivingDeclines(
                capture(NESTED, "justified", thread(NESTED, 500L, FLAT_THREADS), PLAIN_DIFF)));
    verify(store, never()).save(any(), anyInt());
  }

  @Test
  void aRefusedRecordIsNotCounted() throws Exception {
    writeAccess("write");
    when(store.save(any(), anyInt())).thenReturn(RecordOutcome.REFUSED_CAP);

    assertEquals(
        0,
        enabled()
            .captureSurvivingDeclines(
                capture(NESTED, "justified", thread(NESTED, 500L, FLAT_THREADS), PLAIN_DIFF)));
  }

  @Test
  void nothingIsCapturedWhenOffOrNothingWasJustified() {
    var comments = thread(NESTED, 500L, FLAT_THREADS);

    assertEquals(
        0,
        learnings(false, 10, 3000)
            .captureSurvivingDeclines(capture(NESTED, "justified", comments, PLAIN_DIFF)));
    assertEquals(
        0, enabled().captureSurvivingDeclines(capture(NESTED, "resolved", comments, PLAIN_DIFF)));
    assertEquals(
        0,
        enabled()
            .captureSurvivingDeclines(
                new ReviewLearnings.DeclineCapture(
                    "t",
                    SCOPE,
                    "o",
                    "r",
                    1,
                    List.of(),
                    null,
                    List.of(),
                    List.of(),
                    KnownWriters.ALL,
                    () -> "")));
    assertEquals(
        0,
        enabled()
            .captureSurvivingDeclines(
                new ReviewLearnings.DeclineCapture(
                    "t", SCOPE, "o", "r", 1, null, null, null, null, KnownWriters.ALL, () -> "")));
    verifyNoInteractions(store, clientProvider);
  }

  @Test
  void aCaptureCopiesItsListsAndTreatsMissingOnesAsEmpty() {
    var capture =
        new ReviewLearnings.DeclineCapture(
            "t", SCOPE, "o", "r", 1, null, null, null, null, KnownWriters.ALL, null);

    assertTrue(capture.previous().isEmpty());
    assertTrue(capture.statuses().isEmpty());
    assertTrue(capture.inlineComments().isEmpty());
    assertTrue(capture.conversationComments().isEmpty());
  }

  // --- governance ---

  @Test
  void aConventionIsStoredWithItsCommentLink() {
    when(store.save(any(), anyInt())).thenReturn(RecordOutcome.STORED);

    assertEquals(
        RecordOutcome.STORED,
        enabled().rememberConvention(SCOPE, "o", "r", 7, 99L, "maintainer", "Prefer records."));

    var input = ArgumentCaptor.forClass(LearningInput.class);
    verify(store).save(input.capture(), eq(100));
    assertEquals(ReviewLearning.KIND_CONVENTION, input.getValue().kind());
    assertNull(input.getValue().path());
    assertEquals("https://github.com/o/r/pull/7#issuecomment-99", input.getValue().sourceUrl());
  }

  @Test
  void listAndForgetAreScopedToTheRepository() {
    when(store.listActive(SCOPE, 100)).thenReturn(List.of());
    when(store.retract(SCOPE, 5L, "admin"))
        .thenReturn(ReviewLearningService.RetractOutcome.RETRACTED);

    assertTrue(enabled().list(SCOPE).isEmpty());
    assertEquals(
        ReviewLearningService.RetractOutcome.RETRACTED, enabled().forget(SCOPE, 5L, "admin"));
  }

  @Test
  void aLearningOnAWithheldFileIsShownWithoutAModelsTitle() {
    // #1959: the title of a declined finding is a model's words about lines it was shown then.
    var onEnv = declineOn(1, ".env", "Token API_TOKEN=first-value committed", 0);
    var onSource = declineOn(2, "src/App.java", "Mutable image tag", 0);

    var rendered = ReviewLearnings.render(List.of(onEnv, onSource), ".env"::equals);

    assertFalse(rendered.contains("first-value"), rendered);
    assertTrue(
        rendered.contains("Declined finding \"" + WithheldFiles.UNNAMED_FINDING + "\" (medium)"),
        rendered);
    assertTrue(rendered.contains("Declined finding \"Mutable image tag\""), rendered);
  }

  @Test
  void aRecallForAPullRequestWithAWithheldFileReducesTheSectionAndKeepsTheSelection() {
    var title = "The debug flag on the first line is left on";
    when(store.listActive(SCOPE, 100)).thenReturn(List.of(declineOn(7, ".env", title, 0)));

    var recall = enabled().recall(SCOPE, "o/r", List.of(".env"), ".env"::equals);

    assertFalse(recall.section().contains("debug flag"), recall.section());
    assertTrue(recall.section().contains(WithheldFiles.UNNAMED_FINDING), recall.section());
    // The decline check reads the learnings as they were stored.
    assertEquals(title, recall.selected().getFirst().findingTitle());
  }
}
