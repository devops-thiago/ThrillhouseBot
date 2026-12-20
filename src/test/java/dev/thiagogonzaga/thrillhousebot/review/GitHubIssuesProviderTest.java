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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.StalledCalls;
import io.quarkiverse.githubapp.GitHubClientProvider;
import io.smallrye.graphql.client.Response;
import io.smallrye.graphql.client.dynamic.api.DynamicGraphQLClient;
import jakarta.ws.rs.WebApplicationException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.kohsuke.github.GHFileNotFoundException;
import org.kohsuke.github.GHIssue;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GitHub;
import org.kohsuke.github.HttpException;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

class GitHubIssuesProviderTest {

  private static final ObjectMapper JSON = TestMappers.strict();

  private GitHubClientProvider clientProvider;
  private GitHub gitHub;
  private GHRepository repository;
  private DynamicGraphQLClient graphQLClient;
  private GitHubIssuesProvider provider;

  @BeforeEach
  void setUp() throws Exception {
    clientProvider = mock(GitHubClientProvider.class);
    gitHub = mock(GitHub.class);
    repository = mock(GHRepository.class);
    graphQLClient = mock(DynamicGraphQLClient.class);
    when(clientProvider.getInstallationClient(anyLong())).thenReturn(gitHub);
    when(clientProvider.getInstallationGraphQLClient(anyLong())).thenReturn(graphQLClient);
    when(gitHub.getRepository(anyString())).thenReturn(repository);
    // Every number reads as an issue titled after itself unless a test says otherwise.
    when(repository.getIssue(anyInt()))
        .thenAnswer(
            inv -> {
              int n = inv.getArgument(0);
              var issue = mock(GHIssue.class);
              when(issue.getTitle()).thenReturn("issue " + n);
              when(issue.getBody()).thenReturn("body " + n);
              when(issue.isPullRequest()).thenReturn(false);
              return issue;
            });
    provider = providerWaiting(Duration.ofSeconds(StalledCalls.PATIENCE_SECONDS));
  }

  /** A provider that gives the links query {@code linksTimeout}. */
  private GitHubIssuesProvider providerWaiting(Duration linksTimeout) {
    var config = mock(ThrillhouseConfig.class);
    when(config.httpRequestTimeout()).thenReturn(linksTimeout);
    return new GitHubIssuesProvider(clientProvider, config);
  }

  private static IssueTrackerProvider.TicketLookup lookup(String body, boolean fromBranch) {
    return new IssueTrackerProvider.TicketLookup("auth", "o", "r", 42, body, fromBranch, 1L);
  }

  private void graphQl(String json) throws Exception {
    var response = mock(Response.class);
    var parsed = JSON.readTree(json);
    var dataNode = parsed.path("data");
    var dataObj = dataNode.isObject() ? (ObjectNode) dataNode : JSON.createObjectNode();
    when(response.hasData()).thenReturn(true);
    when(response.getData()).thenReturn(dataObj);
    when(response.hasError()).thenReturn(parsed.has("errors"));
    when(response.getErrors()).thenReturn(List.of());
    doReturn(response).when(graphQLClient).executeSync(anyString(), any(java.util.Map.class));
  }

  private static String links(String headRef, String... nameWithOwnerAndNumber) {
    var nodes = new StringBuilder();
    for (var i = 0; i < nameWithOwnerAndNumber.length; i += 2) {
      if (!nodes.isEmpty()) {
        nodes.append(',');
      }
      nodes
          .append("{\"number\":")
          .append(nameWithOwnerAndNumber[i + 1])
          .append(",\"repository\":{\"nameWithOwner\":\"")
          .append(nameWithOwnerAndNumber[i])
          .append("\"}}");
    }
    return "{\"data\":{\"repository\":{\"pullRequest\":{\"headRefName\":\""
        + headRef
        + "\",\"closingIssuesReferences\":{\"totalCount\":"
        + nameWithOwnerAndNumber.length / 2
        + ",\"nodes\":["
        + nodes
        + "]}}}}}";
  }

  private static List<String> keys(List<IssueTrackerProvider.LinkedTicket> tickets) {
    return tickets.stream().map(IssueTrackerProvider.LinkedTicket::key).toList();
  }

  @Test
  void isNamedGithub() {
    assertEquals("github", provider.name());
  }

  @Nested
  class BodyReferences {

    @Test
    void readsEveryClosingKeywordFormInOrder() {
      var body =
          "Closes #1, fixes: #2. Resolved #3\n"
              + "close #4 and FIXED #5 and resolves #6 and fix #7 and closed #8 and resolve #9";
      assertEquals(
          List.of(1, 2, 3, 4, 5, 6, 7, 8, 9), GitHubIssuesProvider.bodyReferences(body, "o", "r"));
    }

    @Test
    void acceptsSameRepositoryQualifiedAndUrlReferencesIgnoringCase() {
      var body = "Closes O/R#11\nFixes https://github.com/o/R/issues/12";
      assertEquals(List.of(11, 12), GitHubIssuesProvider.bodyReferences(body, "o", "r"));
      assertEquals(
          List.of(13),
          GitHubIssuesProvider.bodyReferences("FIXES HTTPS://GitHub.COM/O/r/issues/13", "o", "r"));
    }

    @Test
    void readsIssueUrlsOnTheConfiguredHostOnly() {
      var body =
          """
          Closes https://GHE.example.com/o/r/issues/1
          Closes http://ghe.example.com/o/r/issues/2
          Closes https://github.com/o/r/issues/3
          Closes https://gheXexample.com/o/r/issues/4
          Closes https://ghe.example.com.evil.test/o/r/issues/5
          Closes https://sub.ghe.example.com/o/r/issues/6
          Closes https://evil.test/ghe.example.com/o/r/issues/7
          Closes https://ghe.example.com/o/other/issues/8
          Closes #9, closes o/r#10
          """;

      assertEquals(
          List.of(1, 2, 9, 10),
          GitHubIssuesProvider.bodyReferences(body, "o", "r", "https://ghe.example.com"));
    }

    @Test
    void keepsAConfiguredPortPartOfTheHost() {
      var body =
          "Closes https://ghe.example.com:8443/o/r/issues/1\n"
              + "Closes https://ghe.example.com/o/r/issues/2";

      assertEquals(
          List.of(1),
          GitHubIssuesProvider.bodyReferences(body, "o", "r", "https://ghe.example.com:8443"));
    }

    @Test
    void ignoresCrossRepositoryReferences() {
      var body = "Closes other/repo#1\nFixes https://github.com/o/other/issues/2\nResolves #3";
      assertEquals(List.of(3), GitHubIssuesProvider.bodyReferences(body, "o", "r"));
    }

    @Test
    void ignoresMentionsWithoutAClosingKeyword() {
      assertEquals(
          List.of(),
          GitHubIssuesProvider.bodyReferences("Related to #1, see #2, prefix#3", "o", "r"));
      assertEquals(List.of(), GitHubIssuesProvider.bodyReferences("prefixes #4", "o", "r"));
      assertEquals(
          List.of(),
          GitHubIssuesProvider.bodyReferences("This fixes the bug and closes a gap", "o", "r"));
      assertEquals(List.of(), GitHubIssuesProvider.bodyReferences("Fixes #12345678901", "o", "r"));
    }

    @Test
    void skipsCommentsFencedBlocksAndCodeSpans() {
      var body =
          """
          <!-- Closes #1 -->
          ```
          Fixes #2
          ```
          ~~~
          fixes #5
          ~~~
          Use `closes #3` to link. Resolves #4""";
      assertEquals(List.of(4), GitHubIssuesProvider.bodyReferences(body, "o", "r"));
    }

    @Test
    void skipsCodeSpansOfAnyWidthAndSpansThatWrapALine() {
      assertEquals(
          List.of(4),
          GitHubIssuesProvider.bodyReferences(
              "``Closes #1`` and ``a ` Fixes #2`` and `cmd closes #3\nflag` Resolves #4",
              "o",
              "r"));
    }

    @Test
    void anUnclosedCommentHidesTheRestOfTheBodyLikeHtml() {
      assertEquals(
          List.of(1),
          GitHubIssuesProvider.bodyReferences("Closes #1\n<!-- Closes #2\nFixes #3", "o", "r"));
    }

    @Test
    void aBacktickWithoutACloserInItsParagraphIsText() {
      // The span would have to cross a blank line, so neither backtick opens one.
      assertEquals(
          List.of(1, 2, 3),
          GitHubIssuesProvider.bodyReferences(
              "a ` Closes #1\n\nFixes #2 ` b ` c ``\n\n~ Resolves #3 ~~", "o", "r"));
    }

    @Test
    void aBracketedReferenceAfterTheKeywordStillLinks() {
      assertEquals(
          List.of(12, 13, 14),
          GitHubIssuesProvider.bodyReferences(
              "resolves (https://github.com/o/r/issues/12) fixes [#13] (closes #14) fixes (x)",
              "o",
              "r"));
    }

    @Test
    void aCrlfBlankLineEndsAParagraphLikeAnLfOne() {
      assertEquals(
          List.of(2), GitHubIssuesProvider.bodyReferences("x ` y\r\n\r\nFixes #2 ` b", "o", "r"));
      assertEquals(
          List.of(3), GitHubIssuesProvider.bodyReferences("x ` y\r\rCloses #3 ` b", "o", "r"));
    }

    @Test
    void stripsLongRunsOfSpansInOnePass() {
      var body = "` ".repeat(50_000) + "Closes #7";
      assertEquals(List.of(7), GitHubIssuesProvider.bodyReferences(body, "o", "r"));
      assertEquals("  x  ", GitHubIssuesProvider.withoutNonLinkRegions("`a` x ``b``"));
      assertEquals("x ` y", GitHubIssuesProvider.withoutNonLinkRegions("x ` y"));
    }

    @Test
    void anUnclosedFenceHidesTheRestOfTheBody() {
      assertEquals(
          List.of(1), GitHubIssuesProvider.bodyReferences("Closes #1\n```\nFixes #2", "o", "r"));
    }

    @Test
    void aMidLineMarkerRunWithoutACloserIsText() {
      // #1032: a run of three or more in the middle of a line is no fence.
      for (var marker : List.of("```", "~~~", "````", "~~~~")) {
        var body = "Prose mentioning " + marker + " mid-line.\n\nCloses #17";
        assertEquals(List.of(17), GitHubIssuesProvider.bodyReferences(body, "owner", "repo"));
      }
      assertEquals(List.of(3), GitHubIssuesProvider.bodyReferences("a ``` b Closes #3", "o", "r"));
    }

    @Test
    void aMidLineBacktickRunWithAMatchingCloserIsACodeSpan() {
      assertEquals(
          List.of(2),
          GitHubIssuesProvider.bodyReferences("Prose ```Closes #1``` here. Fixes #2", "o", "r"));
      // A closer of another width does not close it, so the run stays literal.
      assertEquals(
          List.of(1, 2),
          GitHubIssuesProvider.bodyReferences("Prose ```Closes #1`` here. Fixes #2", "o", "r"));
      // At a line start, a backtick in the would-be info string makes it a span, not a fence.
      assertEquals(
          List.of(2), GitHubIssuesProvider.bodyReferences("```Closes #1``` Fixes #2", "o", "r"));
    }

    @Test
    void aFenceAtAValidLineStartStillHidesItsContents() {
      for (var opener :
          List.of(
              "```",
              "   ```",
              ">    ```",
              "> ```",
              ">```",
              "- ```",
              "* ~~~",
              "+ ```",
              "12. ```",
              "3) ```",
              "> - ```")) {
        var close = opener.contains("~") ? "~~~" : "```";
        var body = "Intro.\n" + opener + "\nCloses #1\n" + close + "\nFixes #2";
        assertEquals(List.of(2), GitHubIssuesProvider.bodyReferences(body, "o", "r"), opener);
      }
      // A tilde fence's info string may hold backticks.
      assertEquals(
          List.of(2),
          GitHubIssuesProvider.bodyReferences("~~~ `x`\nCloses #1\n~~~\nFixes #2", "o", "r"));
    }

    @Test
    void notEveryLineStartRunOpensOrClosesAFence() {
      // Text before the marker, or a marker glued to it, opens no fence.
      for (var opener : List.of("x ```", "-```", "a. ```", "1234567890. ```", "x - ```")) {
        var body = opener + " Closes #1\n\nFixes #2";
        assertEquals(List.of(1, 2), GitHubIssuesProvider.bodyReferences(body, "o", "r"), opener);
      }
      // Only a line holding a run at least as long as the opener, and nothing else, closes it.
      var body = "````\nFixes #1\n```\n```` trailing text\nFixes #2\n`````  \nCloses #3";
      assertEquals(List.of(3), GitHubIssuesProvider.bodyReferences(body, "o", "r"));
      assertEquals(
          List.of(4),
          GitHubIssuesProvider.bodyReferences("~~~\nFixes #1\n```\n~~~\nCloses #4", "o", "r"));
    }

    @Test
    void anIndentedCodeBlockLineOpensNoFence() {
      // Four columns of indentation make an indented code block, where a run is literal text;
      // so do five after a list or blockquote marker, and a list number in non-ASCII digits.
      for (var opener : List.of("    ```", "\t```", ">     ```", "-     ```", "\u0661. ```")) {
        var body = "Intro.\n" + opener + "\nCloses #1\n\nFixes #2";
        assertEquals(List.of(1, 2), GitHubIssuesProvider.bodyReferences(body, "o", "r"), opener);
      }
    }

    @Test
    void anOverIndentedMarkerDoesNotCloseAFence() {
      for (var marker : List.of("```", "~~~", "````", "~~~~")) {
        for (var indent : List.of("    ", "\t", "     ")) {
          var body = marker + "\n" + indent + marker + "\nCloses #1\n" + marker + "\nFixes #2";
          assertEquals(List.of(2), GitHubIssuesProvider.bodyReferences(body, "o", "r"), body);
        }
        for (var indent : List.of("", " ", "  ", "   ")) {
          var body = marker + "\nCloses #1\n" + indent + marker + "\nFixes #2";
          assertEquals(List.of(2), GitHubIssuesProvider.bodyReferences(body, "o", "r"), body);
        }
      }
    }

    @Test
    void containerIndentationStillAllowsItsFenceToClose() {
      for (var pair :
          List.of(
              List.of("- ~~~", "    ~~~"),
              List.of("-   ~~~", "       ~~~"),
              List.of("-    ~~~", "        ~~~"),
              List.of("12. ```", "    ```"),
              List.of("> ~~~", ">    ~~~"),
              List.of("> > ~~~", ">    >    ~~~"))) {
        var body = pair.getFirst() + "\nCloses #1\n" + pair.getLast() + "\nFixes #2";
        assertEquals(List.of(2), GitHubIssuesProvider.bodyReferences(body, "o", "r"), body);
      }
    }

    @Test
    void anOverIndentedCloserInsideAContainerStaysCode() {
      for (var pair :
          List.of(
              List.of("> ~~~", "    > ~~~"),
              List.of("> ~~~", ">     ~~~"),
              List.of("- ~~~", "      ~~~"))) {
        var body = pair.getFirst() + "\n" + pair.getLast() + "\nCloses #1\n~~~\nFixes #2";
        assertEquals(List.of(2), GitHubIssuesProvider.bodyReferences(body, "o", "r"), body);
      }
    }

    @Test
    void aTabIndentedQuoteCloserLeavesTheLaterClosingReferenceVisible() {
      // GitHub's GFM renderer leaves #17 outside the quote, then opens a new fence before #2.
      assertEquals(
          List.of(17),
          GitHubIssuesProvider.bodyReferences(
              "> ~~~\n> \t~~~\nCloses #17\n~~~\nFixes #2", "o", "r"));
      assertEquals(
          List.of(17, 2),
          GitHubIssuesProvider.bodyReferences("> ~~~\n> \t~~~\nCloses #17\nFixes #2", "o", "r"));
    }

    @ParameterizedTest
    @MethodSource("tabIndentedFences")
    void tabsAdvanceToColumnStopsInFenceContainers(String opener, String closer) {
      var body = opener + "\nCloses #1\n" + closer + "\nFixes #2";
      assertEquals(List.of(2), GitHubIssuesProvider.bodyReferences(body, "o", "r"), body);
    }

    static Stream<Arguments> tabIndentedFences() {
      return Stream.of(
          Arguments.of("> ~~~", ">\t~~~"),
          Arguments.of("> ~~~", "> \t~~~"),
          Arguments.of("> ~~~", ">  \t~~~"),
          Arguments.of("> ~~~", "> \t ~~~"),
          Arguments.of("> ~~~", "  >\t~~~"),
          Arguments.of("> > ~~~", "> >\t~~~"),
          Arguments.of("> > ~~~", "> \t>\t~~~"),
          Arguments.of("> \t~~~", "> ~~~"),
          Arguments.of("  >\t~~~", "> ~~~"),
          Arguments.of("-\t~~~", "\t~~~"),
          Arguments.of("-\t~~~", "       ~~~"),
          Arguments.of("12.\t~~~", "       ~~~"),
          Arguments.of(" -\t~~~", " \t~~~"),
          Arguments.of("1.\t~~~", "\t~~~"),
          Arguments.of("> -\t~~~", "> \t~~~"));
    }

    @ParameterizedTest
    @MethodSource("overIndentedTabClosers")
    void tabStopsKeepOverIndentedFenceClosersAsCode(String opener, String closer) {
      var body = opener + "\n" + closer + "\nCloses #1\n~~~\nFixes #2";
      assertEquals(List.of(2), GitHubIssuesProvider.bodyReferences(body, "o", "r"), body);
    }

    static Stream<Arguments> overIndentedTabClosers() {
      return Stream.of(
          Arguments.of("~~~", "\t~~~"),
          Arguments.of("~~~", " \t~~~"),
          Arguments.of("> ~~~", ">\t\t~~~"),
          Arguments.of("> ~~~", ">   \t~~~"),
          Arguments.of("> ~~~", ">    \t~~~"),
          Arguments.of("> ~~~", "> \t  ~~~"),
          Arguments.of("- ~~~", "\t\t~~~"),
          Arguments.of("-\t~~~", "        ~~~"),
          Arguments.of("12.\t~~~", "        ~~~"));
    }

    @Test
    void fencesAtTheEdgesOfTheBodyOpenAndCloseLikeAnyOther() {
      // Opened on the body's first line, with or without a container marker before it.
      for (var opener : List.of("```", "  ```", "> ```", "1. ```")) {
        var body = opener + "\nCloses #1\n```\nFixes #2";
        assertEquals(List.of(2), GitHubIssuesProvider.bodyReferences(body, "o", "r"), opener);
      }
      // Opened on the last line: it runs to the end, and so does one closed by nothing.
      assertEquals(List.of(1), GitHubIssuesProvider.bodyReferences("Closes #1\n```", "o", "r"));
      assertEquals(
          List.of(2), GitHubIssuesProvider.bodyReferences("Fixes #2\n```\nCloses #1\n", "o", "r"));
      // Closed on the last line, by an indented closer, or by one with trailing blanks.
      assertEquals(
          List.of(2),
          GitHubIssuesProvider.bodyReferences("Fixes #2\n```\nCloses #1\n```", "o", "r"));
      assertEquals(
          List.of(2),
          GitHubIssuesProvider.bodyReferences("```\nCloses #1\n  > ```\t \nFixes #2", "o", "r"));
    }

    @Test
    void stripsLongRunsOfMidLineMarkersInOnePass() {
      var body = "x ``` y ~~~ ".repeat(20_000) + "\n```x`\n".repeat(20_000) + "Closes #7";
      assertEquals(List.of(7), GitHubIssuesProvider.bodyReferences(body, "o", "r"));
    }

    @Test
    void deduplicatesAndHandlesAnEmptyBody() {
      assertEquals(
          List.of(5), GitHubIssuesProvider.bodyReferences("Fixes #5. Closes #5", "o", "r"));
      assertEquals(List.of(), GitHubIssuesProvider.bodyReferences(null, "o", "r"));
      assertEquals(List.of(), GitHubIssuesProvider.bodyReferences("  ", "o", "r"));
    }
  }

  @Nested
  class BranchNames {

    @Test
    void readsTheIssueNumberFromConventionalBranchNames() {
      assertEquals(57, GitHubIssuesProvider.branchIssueNumber("issue-57"));
      assertEquals(57, GitHubIssuesProvider.branchIssueNumber("issues/57"));
      assertEquals(57, GitHubIssuesProvider.branchIssueNumber("fix/57-short-name"));
      assertEquals(58, GitHubIssuesProvider.branchIssueNumber("feat/58-issue-tracker-context"));
      assertEquals(57, GitHubIssuesProvider.branchIssueNumber("user/GH-57"));
      assertEquals(57, GitHubIssuesProvider.branchIssueNumber("57"));
      assertEquals(57, GitHubIssuesProvider.branchIssueNumber("fix_57_thing"));
    }

    @Test
    void findsNoNumberInOtherBranchNames() {
      assertEquals(0, GitHubIssuesProvider.branchIssueNumber("release/v0.7.0"));
      assertEquals(0, GitHubIssuesProvider.branchIssueNumber("dependabot/maven/foo-1.2.3"));
      assertEquals(0, GitHubIssuesProvider.branchIssueNumber("main"));
      assertEquals(0, GitHubIssuesProvider.branchIssueNumber("feature/login-57"));
      assertEquals(0, GitHubIssuesProvider.branchIssueNumber(""));
      assertEquals(0, GitHubIssuesProvider.branchIssueNumber(null));
    }
  }

  @Nested
  class Precedence {

    @Test
    void bodyLinksComeFirstThenClosingReferencesAreAdded() throws Exception {
      graphQl(links("feat/9-x", "o/r", "3", "o/r", "1"));

      var tickets = provider.linkedTickets(lookup("Closes #1", true), 3);

      assertEquals(List.of("#1", "#3"), keys(tickets));
      assertEquals(GitHubIssuesProvider.VIA_BODY, tickets.get(0).via());
      assertEquals(GitHubIssuesProvider.VIA_CLOSING_REFERENCE, tickets.get(1).via());
      assertEquals("issue 1", tickets.get(0).title());
      assertEquals("body 1", tickets.get(0).body());
    }

    @Test
    void closingReferencesToOtherRepositoriesAreIgnored() throws Exception {
      graphQl(links("main", "someone/else", "3", "O/R", "4"));

      assertEquals(List.of("#4"), keys(provider.linkedTickets(lookup("", false), 3)));
      verify(repository, never()).getIssue(3);
    }

    @Test
    void theBranchNameIsAFallbackOnlyWhenNothingElseLinks() throws Exception {
      graphQl(links("fix/9-thing"));

      var tickets = provider.linkedTickets(lookup("no links here", true), 3);

      assertEquals(List.of("#9"), keys(tickets));
      assertEquals(GitHubIssuesProvider.VIA_BRANCH, tickets.get(0).via());
    }

    @Test
    void aReferenceAfterAMidLineMarkerLinksWhenTheFallbackHasNothing() throws Exception {
      // #1032: the body is the only source when GitHub records no closing reference.
      graphQl(links("main"));
      for (var marker : List.of("```", "~~~")) {
        var body = "Prose mentioning " + marker + " mid-line.\n\nCloses #17";
        assertEquals(List.of("#17"), keys(provider.linkedTickets(lookup(body, false), 3)));
      }
      doThrow(new IllegalStateException("down"))
          .when(graphQLClient)
          .executeSync(anyString(), any(java.util.Map.class));
      assertEquals(
          List.of("#17"),
          keys(
              provider.linkedTickets(
                  lookup("Prose mentioning ``` mid-line.\n\nCloses #17", false), 3)));
    }

    @Test
    void theBranchNameNeverAddsToAnExplicitLink() throws Exception {
      graphQl(links("fix/9-thing"));

      assertEquals(List.of("#1"), keys(provider.linkedTickets(lookup("Fixes #1", true), 3)));
    }

    @Test
    void theBranchNameIsIgnoredWhileTheSwitchIsOff() throws Exception {
      graphQl(links("fix/9-thing"));

      assertEquals(List.of(), provider.linkedTickets(lookup("", false), 3));
      verifyNoInteractions(repository);
    }

    @Test
    void aBranchWithoutANumberLinksNothing() throws Exception {
      graphQl(links("release/v0.7.0"));

      assertEquals(List.of(), provider.linkedTickets(lookup("", true), 3));
    }

    @Test
    void issueZeroIsNeverACandidate() throws Exception {
      graphQl(links("main", "o/r", "0"));

      assertEquals(List.of(), provider.linkedTickets(lookup("Closes #0", false), 3));
      verifyNoInteractions(repository);
    }

    @Test
    void thePullRequestsOwnNumberIsNeverItsTicket() throws Exception {
      graphQl(links("fix/42-self", "o/r", "42"));

      assertEquals(
          List.of("#7"), keys(provider.linkedTickets(lookup("Closes #42 Fixes #7", true), 3)));
      verify(repository, never()).getIssue(42);
    }

    /**
     * L1-V1-1846-02: the closing references are read even when the body's links fill the cap, so
     * the linked set is known; they never take a body link's place among the issues read.
     */
    @Test
    void theClosingReferencesAreReadEvenWhenTheBodyFillsTheCap() throws Exception {
      graphQl(links("main", "o/r", "3"));

      var links = provider.links(lookup("Closes #1 Closes #2", false), 2);

      assertEquals(List.of("#1", "#2"), keys(links.tickets()));
      assertEquals(
          new IssueTrackerProvider.LinkedSet(List.of("#1", "#2", "#3"), true), links.linked());
      verify(repository, never()).getIssue(3);
    }

    /**
     * L1-V1-1846-02: at one issue a round, an author who moves {@code Fixes #5} to {@code Fixes #6}
     * unlinks #5, and its carried gap leaves.
     */
    @Test
    void aGapOnTheIssueTheBodyNoLongerLinksLeavesAtACapOfOne() throws Exception {
      graphQl(links("main"));

      var linked = provider.links(lookup("Fixes #6", false), 1).linked();
      var issues =
          new TicketContextResolver.LinkedIssues(
              "Issues this pull request is linked to: #6\n", linked);

      assertEquals(new IssueTrackerProvider.LinkedSet(List.of("#6"), true), linked);
      assertEquals(
          List.of(),
          DescriptionGapCarryover.stillLinked(
              List.of("Linked issue #5: a cap on uploads — no file sets one."), issues));
    }

    /**
     * L1-V1-1846-04: one page holds ten closing references, so more than that leaves the set not
     * complete, as does an answer that does not say how many there are.
     */
    @Test
    void moreClosingReferencesThanThePageHoldsLeaveTheSetNotComplete() throws Exception {
      var nodes = new StringBuilder();
      for (var i = 1; i <= 10; i++) {
        nodes
            .append(i == 1 ? "" : ",")
            .append("{\"number\":")
            .append(i)
            .append(",\"repository\":{\"nameWithOwner\":\"o/r\"}}");
      }
      var page =
          "{\"data\":{\"repository\":{\"pullRequest\":{\"headRefName\":\"main\","
              + "\"closingIssuesReferences\":{%s\"nodes\":["
              + nodes
              + "]}}}}}";

      graphQl(page.formatted("\"totalCount\":11,"));
      assertFalse(provider.links(lookup("", false), 3).linked().complete());
      graphQl(page.formatted(""));
      assertFalse(provider.links(lookup("", false), 3).linked().complete());
      graphQl(page.formatted("\"totalCount\":10,"));
      assertTrue(provider.links(lookup("", false), 3).linked().complete());
      assertTrue(GitHubIssuesProvider.LINKS_QUERY.contains("totalCount"));
    }

    @Test
    void theQueryAsksForThisPullRequest() throws Exception {
      graphQl(links("main"));

      provider.linkedTickets(lookup("", false), 3);

      var queryCaptor = ArgumentCaptor.forClass(String.class);
      var varsCaptor = ArgumentCaptor.forClass(java.util.Map.class);
      verify(graphQLClient).executeSync(queryCaptor.capture(), varsCaptor.capture());
      assertEquals(GitHubIssuesProvider.LINKS_QUERY, queryCaptor.getValue());
      assertEquals("o", varsCaptor.getValue().get("owner"));
      assertEquals("r", varsCaptor.getValue().get("name"));
      assertEquals(42, varsCaptor.getValue().get("number"));
      assertTrue(GitHubIssuesProvider.LINKS_QUERY.contains("closingIssuesReferences(first: 10)"));
    }
  }

  @Nested
  class Caps {

    @Test
    void stopsAtTheLimit() throws Exception {
      graphQl(links("main"));

      var tickets =
          provider.linkedTickets(lookup("Closes #1 Closes #2 Closes #3 Closes #4", false), 3);

      assertEquals(List.of("#1", "#2", "#3"), keys(tickets));
      verify(repository, never()).getIssue(4);
    }

    @Test
    void anUnreadableCandidateLetsTheNextOneIn() throws Exception {
      graphQl(links("main"));
      when(repository.getIssue(2)).thenThrow(new GHFileNotFoundException("not found"));

      var tickets = provider.linkedTickets(lookup("Closes #1 Closes #2 Closes #3", false), 2);

      assertEquals(List.of("#1", "#3"), keys(tickets));
    }

    @Test
    void triesAtMostTheCandidateCap() throws Exception {
      graphQl(links("main"));
      when(repository.getIssue(anyInt())).thenThrow(new GHFileNotFoundException("not found"));
      var body = new StringBuilder();
      for (var i = 1; i <= 15; i++) {
        body.append("Closes #").append(i).append('\n');
      }

      assertEquals(List.of(), provider.linkedTickets(lookup(body.toString(), false), 5));
      verify(repository, times(GitHubIssuesProvider.MAX_CANDIDATES)).getIssue(anyInt());
    }
  }

  @Nested
  class UnreadableIssues {

    @Test
    void aMissingDeletedOrPrivateIssueIsSkipped() throws Exception {
      graphQl(links("main"));
      when(repository.getIssue(1)).thenThrow(new GHFileNotFoundException("not found"));
      when(repository.getIssue(2))
          .thenThrow(new HttpException("gone", 410, "Gone", "https://api.github.com"));
      when(repository.getIssue(3))
          .thenThrow(new HttpException("forbidden", 403, "Forbidden", "https://api.github.com"));

      assertEquals(
          List.of(), provider.linkedTickets(lookup("Closes #1 Closes #2 Closes #3", false), 3));
    }

    /** #1846: an issue whose read fails is left out of the tickets but is still linked. */
    @Test
    void anIssueThatCouldNotBeReadIsStillReportedLinked() throws Exception {
      graphQl(links("main", "o/r", "3"));
      when(repository.getIssue(2))
          .thenThrow(new HttpException("down", 502, "Bad Gateway", "https://api.github.com"));

      var links = provider.links(lookup("Closes #1 Closes #2", false), 3);

      assertEquals(List.of("#1", "#3"), keys(links.tickets()));
      assertEquals(
          new IssueTrackerProvider.LinkedSet(List.of("#1", "#2", "#3"), true), links.linked());
    }

    @Test
    void anIssueTheBranchNameLinksIsInTheLinkedSet() throws Exception {
      graphQl(links("fix/9-thing"));

      assertEquals(
          new IssueTrackerProvider.LinkedSet(List.of("#9"), true),
          provider.links(lookup("", true), 3).linked());
    }

    /**
     * #1846: the linked set is not known when a link may have been missed, so no carried gap leaves
     * on its account.
     */
    @Test
    void theLinkedSetIsNotKnownWhenALinkMayHaveBeenMissed() throws Exception {
      // The closing references could not be read.
      when(graphQLClient.executeSync(anyString(), any(java.util.Map.class)))
          .thenThrow(new WebApplicationException(502));
      assertFalse(provider.links(lookup("Closes #1", false), 3).linked().complete());
      // They came back without the list.
      graphQl("{\"data\":{\"repository\":{\"pullRequest\":{\"headRefName\":\"main\"}}}}");
      assertFalse(provider.links(lookup("Closes #1", false), 3).linked().complete());
      // The links found are still known, so a gap on one of them is not judged unlinked.
      assertEquals(List.of("#1"), provider.links(lookup("Closes #1", false), 3).linked().keys());
      // A link past the candidate cap was left out.
      graphQl(links("main"));
      var body = new StringBuilder();
      for (var i = 1; i <= GitHubIssuesProvider.MAX_CANDIDATES + 1; i++) {
        body.append("Closes #").append(i).append('\n');
      }
      assertFalse(provider.links(lookup(body.toString(), false), 20).linked().complete());
    }

    @Test
    void aRepeatedLinkOrThePullRequestsOwnNumberLeavesTheSetKnown() throws Exception {
      graphQl(links("main", "o/r", "1", "o/r", "42"));

      assertEquals(
          List.of("#1"), provider.links(lookup("Closes #1 Closes #42", false), 3).linked().keys());
    }

    @Test
    void aPullRequestNumberIsNotAnIssue() throws Exception {
      graphQl(links("main"));
      var prIssue = mock(GHIssue.class);
      when(prIssue.getTitle()).thenReturn("a PR");
      when(prIssue.getBody()).thenReturn("");
      when(prIssue.isPullRequest()).thenReturn(true);
      when(repository.getIssue(5)).thenReturn(prIssue);
      when(repository.getIssue(6)).thenReturn(null);

      assertEquals(List.of(), provider.linkedTickets(lookup("Closes #5 Closes #6", false), 3));
    }

    @Test
    void aFailedOrPartialClosingReferenceReadKeepsTheBodyLinks() throws Exception {
      when(graphQLClient.executeSync(anyString(), any(java.util.Map.class)))
          .thenThrow(new WebApplicationException(502));
      assertEquals(List.of("#1"), keys(provider.linkedTickets(lookup("Closes #1", true), 3)));

      graphQl("{\"data\":null,\"errors\":[{\"message\":\"Resource not accessible\"}]}");
      assertEquals(List.of("#1"), keys(provider.linkedTickets(lookup("Closes #1", true), 3)));

      doReturn(null).when(graphQLClient).executeSync(anyString(), any(java.util.Map.class));
      assertEquals(List.of("#1"), keys(provider.linkedTickets(lookup("Closes #1", true), 3)));

      doThrow(new IllegalStateException("boom"))
          .when(graphQLClient)
          .executeSync(anyString(), any(java.util.Map.class));
      assertEquals(List.of("#1"), keys(provider.linkedTickets(lookup("Closes #1", true), 3)));

      // data == null
      var nullDataResp = mock(Response.class);
      when(nullDataResp.hasData()).thenReturn(true);
      when(nullDataResp.getData()).thenReturn(null);
      when(nullDataResp.hasError()).thenReturn(false);
      doReturn(nullDataResp).when(graphQLClient).executeSync(anyString(), any(java.util.Map.class));
      assertEquals(List.of("#1"), keys(provider.linkedTickets(lookup("Closes #1", true), 3)));

      // hasData false
      var noDataResp = mock(Response.class);
      when(noDataResp.hasData()).thenReturn(false);
      when(noDataResp.hasError()).thenReturn(false);
      doReturn(noDataResp).when(graphQLClient).executeSync(anyString(), any(java.util.Map.class));
      assertEquals(List.of("#1"), keys(provider.linkedTickets(lookup("Closes #1", true), 3)));
    }

    @Test
    void anInterruptedClosingReferenceReadKeepsTheBodyLinksAndTheInterrupt() throws Exception {
      // The query runs on a thread of its own now, so the interrupt that matters is the one on the
      // thread waiting for it: the review's.
      var released = new CountDownLatch(1);
      doAnswer(
              _ -> {
                released.await();
                return null;
              })
          .when(graphQLClient)
          .executeSync(anyString(), any(java.util.Map.class));
      Thread.currentThread().interrupt();
      try {
        assertEquals(List.of("#1"), keys(provider.linkedTickets(lookup("Closes #1", true), 3)));
        assertTrue(Thread.currentThread().isInterrupted());
      } finally {
        Thread.interrupted();
        released.countDown();
      }
    }

    @Test
    void aClosingReferenceReadThatIsNeverAnsweredKeepsTheBodyLinksAndClosesTheClient()
        throws Exception {
      var asked = new CountDownLatch(1);
      var givenUp = new CountDownLatch(1);
      doAnswer(
              _ -> {
                asked.countDown();
                try {
                  return new CountDownLatch(1)
                      .await(StalledCalls.PATIENCE_SECONDS, TimeUnit.SECONDS);
                } finally {
                  givenUp.countDown();
                }
              })
          .when(graphQLClient)
          .executeSync(anyString(), any(java.util.Map.class));
      var impatient = providerWaiting(Duration.ofSeconds(1));

      var outcome =
          StalledCalls.outcomeOf(() -> keys(impatient.linkedTickets(lookup("Closes #1", true), 3)));

      assertEquals(List.of("#1"), outcome.value());
      assertTrue(asked.await(0, TimeUnit.SECONDS), "the query was never sent");
      assertTrue(
          givenUp.await(StalledCalls.PATIENCE_SECONDS, TimeUnit.SECONDS),
          "the query is still waiting");
      verify(graphQLClient, timeout(StalledCalls.PATIENCE_SECONDS * 1000L)).close();
    }

    @Test
    void theClientIsClosedAfterAnAnsweredRead() throws Exception {
      graphQl(links("fix/9-x", "o/r", "3"));

      provider.linkedTickets(lookup("Closes #1", true), 3);

      verify(graphQLClient).close();
    }

    @Test
    void malformedClosingReferencesAreIgnored() throws Exception {
      JsonNode node =
          JSON.readTree(
              "{\"closingIssuesReferences\":{\"nodes\":[{\"number\":\"x\","
                  + "\"repository\":{\"nameWithOwner\":\"o/r\"}},{\"number\":8}]}}");
      assertEquals(List.of(), GitHubIssuesProvider.closingReferences(node, "o", "r"));
    }
  }

  @Test
  void onlyReadsNeverWrites() throws Exception {
    graphQl(links("fix/9-x", "o/r", "3"));

    provider.linkedTickets(lookup("Closes #1", true), 3);

    verify(repository, times(2)).getIssue(anyInt());
    verifyNoMoreInteractions(repository);
    verify(graphQLClient).executeSync(anyString(), any(java.util.Map.class));
    // Closing the client is not a write: it releases the connection the query used.
    verify(graphQLClient).close();
    verifyNoMoreInteractions(graphQLClient);
  }

  @Test
  void aFailedRepositoryLookupIsLoggedAtWarnWithItsError() throws Exception {
    // #1355: a 5xx or rate limit on the lookup drops the linked issues, so it must show.
    doThrow(new HttpException("unavailable", 503, "Service Unavailable", "https://api.github.com"))
        .when(gitHub)
        .getRepository(anyString());

    try (var log = CapturedLog.of(GitHubIssuesProvider.class)) {
      provider.linkedTickets(lookup("Closes #1", true), 3);

      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      assertTrue(warnings.getFirst().contains("unavailable"), warnings.getFirst());
    }
  }

  @Test
  void aRepositoryThatIsNotFoundIsLoggedAtDebugOnly() throws Exception {
    doThrow(new GHFileNotFoundException("Not Found")).when(gitHub).getRepository(anyString());

    try (var log = CapturedLog.of(GitHubIssuesProvider.class)) {
      provider.linkedTickets(lookup("Closes #1", true), 3);

      assertEquals(List.of(), log.at(Level.WARNING));
    }
  }

  @Test
  void repositoryResolutionFailureReturnsEmpty() throws Exception {
    doThrow(new java.io.IOException("boom"))
        .when(gitHub)
        .getRepository(org.mockito.ArgumentMatchers.anyString());

    var tickets = provider.linkedTickets(lookup("Closes #1", true), 3);

    assertEquals(List.of(), tickets);
  }
}
