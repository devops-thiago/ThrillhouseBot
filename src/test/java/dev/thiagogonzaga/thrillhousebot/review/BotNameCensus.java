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
import java.util.ArrayList;
import java.util.List;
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

  private BotNameCensus() {}

  /** What a surface must show, so that the census of a text that lost it fails. */
  enum Shows {
    NAME,
    MENTION
  }

  /**
   * A posted text: its name, how the code that posts it renders it for an installation, what it
   * must show, and its fixed forms, which spell the brand the same way on every installation.
   */
  record Surface(
      String name,
      Function<BotIdentity, String> render,
      Set<Shows> shows,
      List<String> fixedForms) {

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
      return problems.stream();
    }
  }

  /**
   * A run of name characters in a rendered text that holds the brand or one of the installation's
   * mention names, in any case.
   */
  record Token(String text, int start, int end) {

    static List<Token> in(String text, BotIdentity identity) {
      var needles =
          Stream.concat(Stream.of("thrillhouse"), identity.mentionNames().stream())
              .map(Pattern::quote)
              .collect(Collectors.joining("|"));
      var matcher = Pattern.compile(needles, Pattern.CASE_INSENSITIVE).matcher(text);
      var tokens = new ArrayList<Token>();
      var from = 0;
      while (from < text.length() && matcher.find(from)) {
        var start = matcher.start();
        while (start > 0 && BotNameSpelling.isNameCharacter(text.charAt(start - 1))) {
          start--;
        }
        var end = matcher.end();
        while (end < text.length() && BotNameSpelling.isNameCharacter(text.charAt(end))) {
          end++;
        }
        tokens.add(new Token(text, start, end));
        from = end;
      }
      return tokens;
    }

    String word() {
      return text.substring(start, end);
    }

    boolean mentioned() {
      return start > 0 && text.charAt(start - 1) == '@';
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

  /** The agent next steps block of a round that leaves one finding open with no thread. */
  static String agentNextSteps(BotIdentity identity) {
    var finding =
        new Finding(RiskLevel.MEDIUM, Confidence.LOW, "src/A.java", 3, "Check me", "d", null, null);
    var round =
        new ReviewResult(
            List.of(finding),
            0,
            0,
            1,
            0,
            RiskLevel.MEDIUM,
            ReviewState.COMMENT,
            true,
            "summary",
            List.of(),
            List.of(),
            0);
    var state = PrSummaryGenerator.currentState(round, BlockingStrictness.BALANCED);
    return AgentNextSteps.render(
        round,
        HEAD,
        null,
        state,
        FindingsManifest.render(state),
        identity,
        unthreaded -> ManifestThreads.Presence.ABSENT);
  }

  /** The footer of a summary rendered from the installation's configuration. */
  static String summaryFooter(BotIdentity identity) {
    var round =
        new ReviewResult(
            List.of(), 0, 0, 0, 0, null, ReviewState.APPROVE, true, "", List.of(), List.of(), 0);
    var summary =
        new PrSummaryGenerator(configFor(identity)).generate(1, 1, 0, List.of(), null, round);
    return summary.substring(summary.indexOf(ReadBackMarkers.FOOTER));
  }

  /** The notice the publisher posts when a review fails. */
  static String failureNotice(BotIdentity identity) {
    var comments = mock(GitHubCommentClient.class);
    new ReviewPublisher(
            mock(GitHubReviewClient.class),
            comments,
            mock(ReviewThreadService.class),
            mock(SuggestionFormatter.class),
            mock(FollowUpAnalyzer.class),
            mock(PrLabeler.class),
            configFor(identity),
            identity,
            new PendingReviewGuard())
        .postFailureNotice("auth", "o", "r", 1);
    var posted = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(comments)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), posted.capture());
    return posted.getValue().body();
  }

  /** The configuration of an installation on {@code identity}'s logins, branded as shipped. */
  private static ThrillhouseConfig configFor(BotIdentity identity) {
    var config = mock(ThrillhouseConfig.class);
    var github = mock(ThrillhouseConfig.GitHubConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    var diagram = mock(ThrillhouseConfig.DiagramConfig.class);
    var nudge = mock(ThrillhouseConfig.LargePrNudgeConfig.class);
    var collapse = mock(ThrillhouseConfig.SummaryCollapseConfig.class);
    var ribbon = mock(ThrillhouseConfig.SummaryRibbonConfig.class);
    var confidence = mock(ThrillhouseConfig.ReviewConfidenceConfig.class);
    var mergeRisk = mock(ThrillhouseConfig.MergeRiskConfig.class);
    when(config.github()).thenReturn(github);
    when(github.botLogins()).thenReturn(List.copyOf(identity.logins()));
    when(config.review()).thenReturn(review);
    when(review.diagram()).thenReturn(diagram);
    when(review.largePrNudge()).thenReturn(nudge);
    when(review.summaryCollapse()).thenReturn(collapse);
    when(review.summaryRibbon()).thenReturn(ribbon);
    when(review.reviewConfidence()).thenReturn(confidence);
    when(review.mergeRisk()).thenReturn(mergeRisk);
    return config;
  }
}
