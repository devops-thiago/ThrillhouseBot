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

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.mockito.ArgumentCaptor;

/**
 * The census of {@link BotNameSpellingTest}: the posted texts it renders through the code that
 * posts them, and how it reads the names in them.
 */
final class BotNameCensus {

  private static final String HEAD = "abcdef1234567890abcdef1234567890abcdef12";

  private static final String SESSION_URL = "https://bot.example/session/7";

  /** What separates the words of a mention name, such as the hyphen of {@code acme-reviewer}. */
  private static final Pattern WORD_BREAK = Pattern.compile("[^\\p{Alnum}]++");

  /** An {@code @} followed by the guard that keeps GitHub from reading a mention in model text. */
  private static final String GUARDED_AT = "@" + MarkdownProse.MENTION_GUARD;

  private static final Finding KEY_FINDING =
      new Finding(
          RiskLevel.HIGH, Confidence.HIGH, "src/A.java", 3, "Unchecked cast", "d", null, null);

  private static final Finding DOUBTFUL_FINDING =
      new Finding(RiskLevel.MEDIUM, Confidence.LOW, "src/B.java", 9, "Check me", "d", null, null);

  /** The finding of an earlier round the findings round closes. */
  private static final List<ReviewResponse.Finding> EARLIER =
      List.of(
          ReviewResponse.Finding.builder()
              .risk("high")
              .confidence("high")
              .file("src/C.java")
              .line(5)
              .title("Old leak")
              .description("d")
              .build());

  private static final List<PrSummaryGenerator.ChangedFile> CHANGED =
      List.of(
          new PrSummaryGenerator.ChangedFile("src/A.java", "modified"),
          new PrSummaryGenerator.ChangedFile("src/B.java", "modified"),
          new PrSummaryGenerator.ChangedFile("src/C.java", "modified"));

  private static final DiffLineResolver LINES =
      new DiffLineResolver(
          Map.of(
              "src/A.java", "@@ -1,2 +1,4 @@\n a\n+b\n+c\n d",
              "src/B.java", "@@ -9 +9 @@\n-x\n+y",
              "src/C.java", "@@ -5 +5 @@\n-z\n+w"));

  /** What a clean round checked, so its summary has the block that says so. */
  private static final PrSummaryGenerator.CheckedScope CHECKED =
      new PrSummaryGenerator.CheckedScope(
          3,
          0,
          0,
          List.of("security"),
          true,
          true,
          1,
          true,
          true,
          "strict",
          true,
          true,
          0,
          true,
          0,
          0,
          ".github/thrillhousebot.md",
          true);

  private BotNameCensus() {}

  /** What a surface must show, so that the census of a text that lost it fails. */
  enum Shows {
    NAME,
    MENTION
  }

  /**
   * A posted text: its name, how the code that posts it renders it for an installation, what it
   * must show, its fixed forms, which spell the brand the same way on every installation, and the
   * sections it must hold, so that a render that lost a section it turned on fails.
   */
  record Surface(
      String name,
      Function<BotIdentity, String> render,
      Set<Shows> shows,
      List<String> fixedForms,
      List<String> sections) {

    Stream<String> census(BotIdentity identity) {
      var text = render.apply(identity);
      var tokens = Token.in(text, identity);
      var where = name + " under " + identity.logins();
      var problems = new ArrayList<String>();
      tokens.stream()
          .filter(token -> !token.allowed(identity, fixedForms))
          .forEach(token -> problems.add(where + ": " + token.excerpt()));
      if (shows.contains(Shows.NAME) && tokens.stream().noneMatch(t -> t.names(identity))) {
        problems.add(where + " does not show " + identity.displayName());
      }
      if (shows.contains(Shows.MENTION) && tokens.stream().noneMatch(t -> t.mentions(identity))) {
        problems.add(where + " does not show @" + identity.primaryMention());
      }
      fixedForms.stream()
          .filter(form -> !text.contains(form))
          .forEach(form -> problems.add(where + " no longer holds the fixed form " + form));
      sections.stream()
          .filter(section -> !text.contains(section))
          .forEach(section -> problems.add(where + " no longer holds " + section));
      return problems.stream();
    }
  }

  /**
   * A run of name characters in a rendered text that holds the brand, or one of the installation's
   * mention names in any case and with whitespace, a dot, an underscore, a hyphen or nothing
   * between its words.
   */
  record Token(String text, int start, int end) {

    static List<Token> in(String text, BotIdentity identity) {
      var needles =
          Stream.concat(
                  Stream.of(Pattern.quote("thrillhouse")),
                  identity.mentionNames().stream().map(Token::spelledAnyWay))
              .collect(Collectors.joining("|"));
      var matcher = Pattern.compile(needles, Pattern.CASE_INSENSITIVE).matcher(text);
      var tokens = new ArrayList<Token>();
      var from = 0;
      while (from < text.length() && matcher.find(from)) {
        var first = matcher.start();
        while (first > 0 && BotNameSpelling.isNameCharacter(text.charAt(first - 1))) {
          first--;
        }
        var past = matcher.end();
        while (past < text.length() && BotNameSpelling.isNameCharacter(text.charAt(past))) {
          past++;
        }
        tokens.add(new Token(text, first, past));
        from = past;
      }
      return tokens;
    }

    /**
     * {@code mention} as a pattern that also takes its words in another case and with whitespace, a
     * dot, an underscore, a hyphen or nothing between them: {@code acme reviewer}, {@code
     * acme_reviewer} or {@code AcmeReviewer} for {@code acme-reviewer}. Another joiner, such as
     * {@code /}, is not read. A mention with no letter or digit has no words, and is matched as
     * written.
     */
    private static String spelledAnyWay(String mention) {
      var words =
          Arrays.stream(WORD_BREAK.split(mention))
              .filter(word -> !word.isEmpty())
              .map(Pattern::quote)
              .toList();
      return words.isEmpty() ? Pattern.quote(mention) : String.join("[\\s._-]*+", words);
    }

    String word() {
      return text.substring(start, end);
    }

    /** Whether an {@code @} stands before the token, or the guard written after an {@code @}. */
    boolean mentioned() {
      return text.startsWith("@", start - 1)
          || text.startsWith(GUARDED_AT, start - GUARDED_AT.length());
    }

    boolean names(BotIdentity identity) {
      return !mentioned() && word().equals(identity.displayName());
    }

    boolean mentions(BotIdentity identity) {
      return mentioned() && word().equals(identity.primaryMention());
    }

    boolean allowed(BotIdentity identity, List<String> fixedForms) {
      if (mentioned()) {
        return mentions(identity);
      }
      return names(identity)
          || isMachineForm()
          || fixedForms.stream().anyMatch(form -> BotNameSpelling.spans(text, form, start, end));
    }

    /** Whether the token is a machine form: the brand opens it, or follows a header's "X-". */
    private boolean isMachineForm() {
      var brand = BotNameSpelling.BRAND.matcher(text).region(start, end);
      if (!brand.find()) {
        return false;
      }
      var lead = text.substring(start, brand.start());
      return (lead.isEmpty() || "X-".equals(lead))
          && BotNameSpelling.spellingAt(text, brand.start()) == BotNameSpelling.Spelling.MACHINE;
    }

    String excerpt() {
      return BotNameSpelling.excerpt(text, start, end);
    }
  }

  /** The summary of a round that raised a blocking and a doubtful finding and closed one. */
  static String findingsSummary(BotIdentity identity) {
    return postedSummary(identity, true, true);
  }

  /** The same summary with the agent block off, so its doubtful finding says how to clear it. */
  static String findingsSummaryWithoutAgentBlock(BotIdentity identity) {
    return postedSummary(identity, true, false);
  }

  /** The summary of a round with nothing to report, its tagline and its checked scope. */
  static String cleanSummary(BotIdentity identity) {
    return postedSummary(identity, false, true);
  }

  /**
   * The summary comment as the publisher posts it, from the summary the generator writes, both
   * configured as {@link #configFor} sets them.
   */
  private static String postedSummary(BotIdentity identity, boolean findings, boolean agentBlock) {
    var config = configFor(identity, agentBlock);
    var sources =
        findings
            ? PrSummaryGenerator.DescriptionSources.builder().previousFindings(EARLIER).build()
            : PrSummaryGenerator.DescriptionSources.NONE.withChecked(CHECKED);
    var summary =
        new PrSummaryGenerator(config)
            .generate(
                new PrSummaryGenerator.SummaryRequest(
                    CHANGED.size(),
                    40,
                    10,
                    CHANGED,
                    overview(findings),
                    round(identity, findings, "")),
                new PrSummaryGenerator.SummaryInputs(sources, SESSION_URL, HEAD, ""));
    var comments = mock(GitHubCommentClient.class);
    publisher(config, identity, comments)
        .publishSummary(
            new ReviewPublisher.SummaryRequest(
                "auth",
                "o",
                "r",
                1,
                round(identity, findings, summary),
                true,
                "Adds a cast to the parser.",
                LINES,
                HEAD,
                findings ? EARLIER : List.of(),
                InlineComments.NONE));
    return posted(comments);
  }

  private static ReviewResult round(BotIdentity identity, boolean findings, String summary) {
    if (!findings) {
      return ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
          .firstReview(true)
          .summaryMarkdown(summary)
          .build();
    }
    var closed =
        new ReviewResult.PreviousFindingStatus(
            1, "resolved", FollowUpAnalyzer.conversationClearedNote(identity));
    return ReviewResult.builder(
            List.of(KEY_FINDING, DOUBTFUL_FINDING),
            ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
        .highCount(1)
        .mediumCount(1)
        .highestRisk(RiskLevel.HIGH)
        .summaryMarkdown(summary)
        .previousStatuses(List.of(closed))
        .build();
  }

  private static ReviewResponse.Summary overview(boolean findings) {
    return ReviewResponse.Summary.builder()
        .totalFindings(findings ? 2 : 0)
        .high(findings ? 1 : 0)
        .medium(findings ? 1 : 0)
        .overallAssessment("The change reads well.")
        .prPurpose("Adds a cast to the parser.")
        .fileSummaries(
            CHANGED.stream()
                .map(file -> new ReviewResponse.FileSummary(file.path(), "Changes the parser."))
                .toList())
        .walkthroughDiagram("flowchart TD\n  A --> B")
        .build();
  }

  /** The notice the publisher posts when a review fails. */
  static String failureNotice(BotIdentity identity) {
    var comments = mock(GitHubCommentClient.class);
    publisher(configFor(identity, true), identity, comments)
        .postFailureNotice("auth", "o", "r", 1, 0);
    return posted(comments);
  }

  private static ReviewPublisher publisher(
      ThrillhouseConfig config, BotIdentity identity, GitHubCommentClient comments) {
    return new ReviewPublisher(
        mock(GitHubReviewClient.class),
        comments,
        mock(ReviewThreadService.class),
        mock(SuggestionFormatter.class),
        mock(FollowUpAnalyzer.class),
        mock(PrLabeler.class),
        config,
        identity,
        new PendingReviewGuard(),
        new StrandedThreads(mock(GitHubReviewClient.class), identity, new WithdrawalTiming()));
  }

  /** The one comment posted through {@code comments}, as GitHub gets it. */
  private static String posted(GitHubCommentClient comments) {
    var posted = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(comments)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), posted.capture());
    return posted.getValue().body();
  }

  /**
   * The configuration of an installation on {@code identity}'s logins, branded as shipped, with
   * every summary section turned on and the agent block as {@code agentBlock} says. No finding is
   * posted inline, so each one is listed with the comment that clears it.
   */
  private static ThrillhouseConfig configFor(BotIdentity identity, boolean agentBlock) {
    var config = mock(ThrillhouseConfig.class);
    var github = mock(ThrillhouseConfig.GitHubConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    when(config.github()).thenReturn(github);
    when(github.botLogins()).thenReturn(List.copyOf(identity.logins()));
    when(github.writeRetryBudget()).thenReturn(Duration.ofMinutes(5));
    when(config.review()).thenReturn(review);
    when(review.blockingStrictness()).thenReturn("balanced");
    when(review.maxReviewComments()).thenReturn(0);
    var diagram = mock(ThrillhouseConfig.DiagramConfig.class);
    when(diagram.enabled()).thenReturn(true);
    when(review.diagram()).thenReturn(diagram);
    var nudge = mock(ThrillhouseConfig.LargePrNudgeConfig.class);
    when(nudge.enabled()).thenReturn(true);
    when(nudge.minFiles()).thenReturn(1);
    when(nudge.minChangedLines()).thenReturn(1);
    when(review.largePrNudge()).thenReturn(nudge);
    var collapse = mock(ThrillhouseConfig.SummaryCollapseConfig.class);
    when(review.summaryCollapse()).thenReturn(collapse);
    var ribbon = mock(ThrillhouseConfig.SummaryRibbonConfig.class);
    when(ribbon.enabled()).thenReturn(true);
    when(ribbon.impactLine()).thenReturn(true);
    when(ribbon.reviewTimeEnabled()).thenReturn(true);
    when(review.summaryRibbon()).thenReturn(ribbon);
    var confidence = mock(ThrillhouseConfig.ReviewConfidenceConfig.class);
    when(confidence.enabled()).thenReturn(true);
    when(review.reviewConfidence()).thenReturn(confidence);
    var mergeRisk = mock(ThrillhouseConfig.MergeRiskConfig.class);
    when(mergeRisk.enabled()).thenReturn(true);
    when(mergeRisk.minFiles()).thenReturn(1);
    when(review.mergeRisk()).thenReturn(mergeRisk);
    var deepLinks = mock(ThrillhouseConfig.SummaryDeepLinksConfig.class);
    when(deepLinks.enabled()).thenReturn(true);
    when(review.summaryDeepLinks()).thenReturn(deepLinks);
    var agent = mock(ThrillhouseConfig.AgentNextStepsConfig.class);
    when(agent.enabled()).thenReturn(agentBlock);
    when(review.agentNextSteps()).thenReturn(agent);
    var closedList = mock(ThrillhouseConfig.SummaryClosedListConfig.class);
    when(closedList.enabled()).thenReturn(true);
    when(review.summaryClosedList()).thenReturn(closedList);
    return config;
  }
}
