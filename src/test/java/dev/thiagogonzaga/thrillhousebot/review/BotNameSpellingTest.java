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
import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/**
 * Keeps the bot's name spelt one way in what it posts.
 *
 * <p>One summary comment named the bot {@code Thrillhousebot} in its agent next steps block and
 * {@code ThrillhouseBot} in its footer, because two methods worked the name out. The review failure
 * notice asked for {@code @Thrillhousebot review}, a mention that an App with its own slug does not
 * answer. So this test holds these rules over the sources under {@code src/main/java}, read through
 * {@link MainSources}:
 *
 * <ol>
 *   <li>The display name has one producer, {@link BotIdentity#displayName()}. No other source reads
 *       {@code BotIdentity.DEFAULT_LOGINS} or {@code DEFAULT_DISPLAY_NAME} but the statements in
 *       {@link #SHIPPED_READS}, and none upper-cases a mention, directly or through one of {@link
 *       #UPPER_CASING_HELPERS}.
 *   <li>Every spelling of the brand in a string literal or text block is the name {@code
 *       ThrillhouseBot}, the tagline, a machine form in its shape, or an exception in {@link #KEPT}
 *       with its reason. An {@code @} before the brand and a default slug or login written out are
 *       always exceptions.
 *   <li>A literal ending in an {@code @} is followed by a read of {@link
 *       BotIdentity#primaryMention()}, or is in {@link #KEPT_JOINTS} with its reason.
 *   <li>On each surface in {@link #SURFACES}, rendered for both shipped logins and a custom one,
 *       every name is the installation's display name, {@code @} and its primary mention, a machine
 *       form or a fixed form of that surface.
 * </ol>
 */
class BotNameSpellingTest {

  /** The product's name, which the shipped logins are named by. */
  private static final String PRODUCT_NAME = "ThrillhouseBot";

  private static final Pattern BRAND = Pattern.compile("thrillhouse", Pattern.CASE_INSENSITIVE);

  private static final int BRAND_LENGTH = "thrillhouse".length();

  private static final String TAGLINE = "Everything's coming up Thrillhouse!";

  /** Where the brand starts in {@link #TAGLINE}. */
  private static final int TAGLINE_BRAND = TAGLINE.lastIndexOf("Thrillhouse");

  /**
   * The machine forms read where the brand starts, each before the lower-case letter of a name: a
   * config key or file name ({@code thrillhousebot.review}, {@code thrillhousebot.yml}), a marker
   * or manifest name ({@code thrillhousebot:summary}), a metric or cookie name ({@code
   * thrillhouse.reviews}, {@code thrillhouse_session}), an environment variable ({@code
   * THRILLHOUSEBOT_AI}) and the fence around untrusted prompt data.
   */
  private static final Pattern MACHINE_FORM =
      Pattern.compile(
          "(?:thrillhousebot|thrillhouse-bot)[.:][a-z]|thrillhouse[._][a-z]|THRILLHOUSEBOT_[A-Z]"
              + "|THRILLHOUSEBOT-UNTRUSTED-DATA-");

  /** The opening of the outgoing webhook's headers, such as {@code X-Thrillhousebot-Event}. */
  private static final String HEADER_PREFIX = "X-Thrillhousebot-";

  /** How a hidden marker names the bot, read where a literal ends with its opening. */
  private static final String MARKER_SLUG = "thrillhousebot:";

  /** The namespace of the branches {@code /fix} pushes. */
  private static final String BRANCH_NAMESPACE = "thrillhousebot/";

  private static final String BOT_SUFFIX = "[bot]";

  /** A call that upper-cases: {@code toUpperCase}, or {@code toTitleCase} of {@code Character}. */
  private static final Pattern UPPER_CASING = Pattern.compile("\\bto(?:Upper|Title)Case\\s*\\(");

  /** A read of a mention or of the logins it comes from. */
  private static final String MENTION_READ =
      "\\b(?:primaryMention|mentionNames|logins|botLogins)\\s*\\(\\s*\\)";

  /** A variable or field given a mention, such as {@code mention = identity.primaryMention()}. */
  private static final Pattern MENTION_HOLDER =
      Pattern.compile("\\b(\\w+)\\s*=(?!=)[^;]*?" + MENTION_READ);

  /** A name that says it holds a mention, such as a parameter {@code mention}. */
  private static final Pattern MENTION_NAME =
      Pattern.compile("\\b(?=[a-z])\\w*[mM]ention\\w*\\b(?!\\s*\\()");

  /** A method that returns a String: its name and its parameters, up to its opening brace. */
  private static final Pattern STRING_METHOD =
      Pattern.compile("\\bString\\s+(\\w+)\\s*\\(([^()]*)\\)\\s*(?:throws\\s+[\\w.,\\s]+)?\\{");

  private static final Pattern STRING_PARAMETER = Pattern.compile("\\bString\\s+(\\w+)");

  /**
   * The methods that return one of their String parameters upper-cased, each with what it
   * upper-cases: given a mention, each would be a second producer of the name.
   */
  private static final List<Kept> UPPER_CASING_HELPERS =
      List.of(
          new Kept(
              "config/StartupConfigValidator.java",
              "modelEnvPrefix",
              "a model's name in an environment variable"),
          new Kept(
              "config/StartupConfigValidator.java",
              "separatorInsensitive",
              "a setting's value compared without case or separators"),
          new Kept("review/CiFailureCitations.java", "folded", "a test name compared without case"),
          new Kept(
              "review/OverviewScreen.java",
              "withoutInventedTickets",
              "ticket keys compared in upper case"),
          new Kept(
              "review/PromptLabelScrubber.java", "upperOrEmpty", "a label compared in upper case"),
          new Kept(
              "review/PromptLabelScrubber.java",
              "noteFollower",
              "the word after a note label it removes"),
          new Kept(
              "review/PromptLabelScrubber.java",
              "capitalize",
              "the opening of a sentence a removed label leaves"),
          new Kept("review/ReviewResult.java", "capitalize", "the opening of a status note"),
          new Kept("review/WeighedFindings.java", "folded", "a title compared without case"),
          new Kept(
              "review/ai/DescriptionGapLabels.java",
              "capitalized",
              "the opening of a description gap"));

  /** A call that upper-cases, by itself or through one of {@link #UPPER_CASING_HELPERS}. */
  private static final Pattern UPPER_CASING_CALL =
      Pattern.compile(
          UPPER_CASING.pattern()
              + UPPER_CASING_HELPERS.stream()
                  .map(Kept::fragment)
                  .distinct()
                  .collect(Collectors.joining("|", "|\\b(?:", ")\\s*\\(")));

  private static final Pattern STATEMENT_END = Pattern.compile("[;{}]");

  private static final Pattern WHITESPACE = Pattern.compile("\\s+");

  private static final String LOG_LINE =
      "a log line, never posted, that names the comment as the shipped login writes it";

  private static final String READ_BACK =
      "the sentence earlier builds posted, which a later round reads back from their review bodies"
          + " word for word";

  private static final String METER = "the meter name, which dashboards and alerts read";

  /**
   * The spellings kept as they are written, each with a fragment of its file around it. The
   * fragment of a default slug or login written out ({@link Spelling#IDENTITY}) holds its whole
   * literal, quotes included, and the code around it.
   */
  private static final List<Kept> KEPT =
      List.of(
          new Kept(
              "review/FollowUpAnalyzer.java",
              "@thrillhousebot resolved comment on the PR conversation",
              LOG_LINE),
          new Kept(
              "review/FollowUpAnalyzer.java", "a maintainer replied an @thrillhousebot", LOG_LINE),
          new Kept(
              "review/FollowUpAnalyzer.java",
              "@thrillhousebot declined comment on the PR conversation",
              LOG_LINE),
          new Kept(
              "review/ReviewContextLoader.java",
              "so an \\\"@thrillhousebot resolved\\\" directive among",
              LOG_LINE),
          new Kept(
              "review/ReviewResult.java",
              "clear it by commenting `@thrillhousebot resolved <path>:<line> — <the",
              READ_BACK),
          new Kept(
              "review/ReviewResult.java",
              "clear it by commenting `@thrillhousebot resolved path/to/File.java:42 —",
              READ_BACK),
          new Kept(
              "config/ThrillhouseConfig.java",
              "@ConfigMapping(prefix = \"thrillhousebot\")",
              "the configuration prefix"),
          new Kept(
              "config/ThrillhouseConfig.java",
              "@WithDefault(\"thrillhousebot[bot],thrillhouse-bot[bot]\")",
              "the default of GITHUB_BOT_LOGINS"),
          new Kept(
              "config/BotIdentity.java",
              "List.of(\"thrillhousebot[bot]\", \"thrillhouse-bot[bot]\")",
              "BotIdentity.DEFAULT_LOGINS, the shipped logins"),
          new Kept(
              "config/BotIdentity.java",
              "DEFAULT_DISPLAY_NAME = \"ThrillhouseBot\"",
              "BotIdentity.DEFAULT_DISPLAY_NAME, the name of the shipped logins"),
          new Kept(
              "notification/NotificationPayloads.java",
              "bot.put(\"name\", \"thrillhousebot\")",
              "the bot.name of the outgoing webhook's payload"),
          new Kept(
              "observability/ReviewOutcomeMetrics.java",
              "otel.getMeter(\"thrillhousebot\")",
              METER),
          new Kept("review/ReviewSkipEmitter.java", "otel.getMeter(\"thrillhousebot\")", METER),
          new Kept(
              "review/ai/OtelObservabilityListener.java",
              "otel.getMeter(\"thrillhousebot\")",
              METER),
          new Kept(
              "review/ReviewDispatcher.java",
              "openTelemetry.getTracer(\"thrillhousebot\")",
              "the tracer name, which traces are filed under"));

  /** A read of the shipped identity BotIdentity spells out. */
  private static final Pattern SHIPPED_READ =
      Pattern.compile("\\bDEFAULT_(?:LOGINS|DISPLAY_NAME)\\b");

  /** The statements outside BotIdentity that read the shipped identity, each as one line. */
  private static final List<Kept> SHIPPED_READS =
      List.of(
          new Kept(
              "review/BrandChrome.java",
              "return botIdentity == null ? BotIdentity.DEFAULT_DISPLAY_NAME :"
                  + " botIdentity.displayName()",
              "displayName(BotIdentity) given no identity"),
          new Kept(
              "review/BrandChrome.java",
              "return displayName == null || displayName.isBlank() ?"
                  + " BotIdentity.DEFAULT_DISPLAY_NAME : displayName.strip()",
              "a heading or footer given no name"));

  /** An operand that reads the installation's mention, as written or escaped for markdown. */
  private static final Pattern MENTION_OPERAND =
      Pattern.compile(
          "(?:\\w+(?:\\(\\))?\\.)*primaryMention\\(\\)"
              + "|MarkdownSafe\\.\\w+\\((?:\\w+(?:\\(\\))?\\.)*primaryMention\\(\\)\\)");

  /** A placeholder in a code span right after an {@code @}: {@code `@%s} or {@code `@{name}}. */
  private static final Pattern PLACEHOLDER_AFTER_AT = Pattern.compile("`@[%{]");

  private static final String APPEND = ".append(";

  /** What ends an operand outside brackets of its own. */
  private static final String OPERAND_END = "+,;?:)]}";

  /** An {@code @} written as a Unicode escape at the end of a literal. */
  private static final Pattern ESCAPED_AT_END = Pattern.compile("\\\\u+0040$");

  private static final String USER_LOGIN = "a user's login, not the bot's";

  private static final String CLEARING =
      "clearingInstruction(BotIdentity) joins it with BotIdentity.primaryMention()";

  /**
   * The mentions built after an {@code @} that do not read the installation's mention, each with
   * its operand, or with nothing joined there, with the code around its literal or placeholder.
   */
  private static final List<Kept> KEPT_JOINTS =
      List.of(
          new Kept("review/FixService.java", "task.login()", USER_LOGIN),
          new Kept("review/FollowUpAnalyzer.java", "author", USER_LOGIN),
          new Kept("review/MaintainerReplyService.java", "author", USER_LOGIN),
          new Kept("review/ReviewLearnings.java", "learning.author()", USER_LOGIN),
          new Kept(
              "review/MarkdownSafe.java",
              "MarkdownProse.MENTION_GUARD",
              "the guard that keeps an @ in model text from notifying anyone"),
          new Kept(
              "review/MarkdownProse.java",
              "sb.append('@');",
              "writes an @ of model text back, with the guard after it"),
          new Kept(
              "review/SourceLineCode.java",
              "LITERAL_PREFIX = \"fFrRbBuU$@\"",
              "the characters of a string-literal prefix in a reviewed file"),
          new Kept(
              "review/OpenFindingNames.java",
              "\"To clear an item that has no review thread, comment `@\"",
              CLEARING),
          new Kept(
              "review/OpenFindingNames.java",
              "\" resolved <path>:<line> — <title>` on this pull request once it is fixed, or `@\"",
              CLEARING),
          new Kept(
              "webhook/CommentCommandService.java",
              "`@{botMention} review`",
              "/help puts MarkdownSafe.inlineCode(primaryMention()) in its place"));

  /** The logins each surface is rendered for: both shipped ones and a custom one. */
  private static final List<String> CENSUS_LOGINS =
      List.of("thrillhousebot[bot]", "thrillhouse-bot[bot]", "acme-reviewer[bot]");

  /**
   * The posted texts the census reads. A surface added here is rendered through the code that posts
   * it, under every login in {@link #CENSUS_LOGINS}.
   */
  private static final List<Surface> SURFACES =
      List.of(
          new Surface(
              "agent next steps",
              BotNameSpellingTest::agentNextSteps,
              EnumSet.of(Shows.NAME, Shows.MENTION),
              List.of()),
          new Surface(
              "summary footer",
              BotNameSpellingTest::summaryFooter,
              EnumSet.of(Shows.NAME),
              List.of()),
          new Surface(
              "failure notice",
              BotNameSpellingTest::failureNotice,
              EnumSet.of(Shows.MENTION),
              // OutdatedOutputHider finds a superseded notice by this opening.
              List.of(OutdatedOutputHider.REVIEW_FAILED_OPENING)));

  private static final String HEAD = "abcdef1234567890abcdef1234567890abcdef12";

  @ParameterizedTest
  @ValueSource(strings = {"thrillhousebot[bot]", "ThrillhouseBot[bot]", "thrillhouse-bot[bot]"})
  void aShippedLoginIsNamedAsTheProductIsSpelt(String login) {
    var identity = BotIdentity.of(login);

    assertEquals(PRODUCT_NAME, identity.displayName());
    assertEquals(identity.displayName(), BrandChrome.displayName(identity));
  }

  @Test
  void theDisplayNameHasOneProducer() {
    var unset = BotIdentity.from(null);
    var custom = BotIdentity.of("acme-reviewer[bot]");

    assertEquals(PRODUCT_NAME, unset.displayName());
    assertEquals(unset.displayName(), BrandChrome.displayName(unset));
    assertEquals("Acme-reviewer", custom.displayName());
    assertEquals(custom.displayName(), BrandChrome.displayName(custom));
    assertEquals(PRODUCT_NAME, BrandChrome.displayName(null));
  }

  @Test
  void everySpellingOfTheBrandInMainSourcesIsOneTheBotWritesOnEveryInstallation()
      throws IOException {
    var listed = MainSources.all().stream().flatMap(Match::in).filter(Match::needsListing).toList();

    assertEquals(
        List.of(),
        listed.stream()
            .filter(match -> KEPT.stream().noneMatch(kept -> kept.covers(match)))
            .map(Match::report)
            .toList(),
        "spell the name " + PRODUCT_NAME + " and take a mention from BotIdentity.primaryMention()");
    assertEquals(
        List.of(),
        KEPT.stream().filter(kept -> listed.stream().noneMatch(kept::covers)).toList(),
        "an exception no longer matches anything");
  }

  /** The scan reads string literals and text blocks, and nothing in a comment. */
  @Test
  void theScanTellsTheSpellingsApartAndSkipsComments() {
    var source =
        """
        class Sample {
          // Ask @Thrillhousebot review: a comment is not posted.
          /* THRILLHOUSEBOT, Thrillhousebot */
          char quote = '"';
          String retry = "Please reply with `@Thrillhousebot review` to retry.";
          String prose = "Thrillhousebot found nothing.";
          String shout = "THRILLHOUSEBOT found nothing.";
          String hail = "@ThrillhouseBot, look";
          String block = \"""
              ask @thrillhousebot review
              \""";
          String slug = "thrillhousebot review";
          String joined = "NotThrillhouseBot";
          String name = "ThrillhouseBot review could not be completed.";
          String marker = "<!-- thrillhousebot:summary -->";
          String prefix = "thrillhousebot";
          String tagline = "Everything's coming up Thrillhouse!";
          String header = "X-Thrillhousebot-Event";
          String site = "https://devops-thiago.github.io/ThrillhouseBot/";
          String sentence = "This summary was written by thrillhousebot.";
          String colon = "Ask thrillhousebot: it answers in the thread.";
          String ending = "Comment `/review` to ask thrillhousebot";
          String slash = "Ask thrillhousebot/the bot for a review.";
          String alternate = "thrillhouse-bot";
          String login = "ThrillhouseBot[bot]";
          String opening = "<!-- thrillhousebot:";
          String closing = "<!-- /thrillhousebot:";
          String key = "(thrillhousebot.review.max-ai-calls)";
          String file = ".github/thrillhousebot.yml";
          String branch = "thrillhousebot/";
          String path = "/repos/{owner}/{repo}/git/refs/heads/thrillhousebot/{name}";
          String env = "THRILLHOUSEBOT_AI_MODELS_";
          String metric = "thrillhouse.reviews.total";
          String cookie = "thrillhouse_session";
          String fence = "[[THRILLHOUSEBOT-UNTRUSTED-DATA-";
        }
        """;

    assertEquals(
        List.of(
            "Sample.java:5 MENTION",
            "Sample.java:6 OTHER",
            "Sample.java:7 OTHER",
            "Sample.java:8 MENTION",
            "Sample.java:9 MENTION",
            "Sample.java:12 OTHER",
            "Sample.java:13 OTHER",
            "Sample.java:14 NAME",
            "Sample.java:15 MACHINE",
            "Sample.java:16 IDENTITY",
            "Sample.java:17 TAGLINE",
            "Sample.java:18 MACHINE",
            "Sample.java:19 MACHINE",
            "Sample.java:20 OTHER",
            "Sample.java:21 OTHER",
            "Sample.java:22 OTHER",
            "Sample.java:23 OTHER",
            "Sample.java:24 IDENTITY",
            "Sample.java:25 IDENTITY",
            "Sample.java:26 MACHINE",
            "Sample.java:27 MACHINE",
            "Sample.java:28 MACHINE",
            "Sample.java:29 MACHINE",
            "Sample.java:30 MACHINE",
            "Sample.java:31 MACHINE",
            "Sample.java:32 MACHINE",
            "Sample.java:33 MACHINE",
            "Sample.java:34 MACHINE",
            "Sample.java:35 MACHINE"),
        Match.in(MainSources.of("Sample.java", source))
            .map(match -> match.where() + " " + match.spelling())
            .toList());
  }

  /**
   * A shipped slug written out is how a second producer of the name told the default logins apart
   * ({@code "thrillhousebot".equalsIgnoreCase(mention)}), and the product's name is the same slug
   * in other case, so each is kept only by the code around it: the fragment holds the whole
   * literal, quotes included, and a bare slug keeps nothing.
   */
  @Test
  void aWrittenOutSlugIsKeptOnlyByTheCodeAroundIt() {
    var source =
        MainSources.of(
            "Sample.java",
            """
            class Sample {
              Meter meter = otel.getMeter("thrillhousebot");
              String name(String mention) {
                return "thrillhousebot".equalsIgnoreCase(mention) ? "ThrillhouseBot" : mention;
              }
            }
            """);
    var listed = Match.in(source).filter(Match::needsListing).toList();
    var meter = new Kept("Sample.java", "getMeter(\"thrillhousebot\")", METER);
    var bare = new Kept("Sample.java", "thrillhousebot", METER);

    assertEquals(List.of(true, false, false), listed.stream().map(meter::covers).toList());
    assertEquals(List.of(false, false, false), listed.stream().map(bare::covers).toList());
  }

  @Test
  void anExceptionCoversOnlyTheSpellingItsFragmentHolds() {
    var source =
        MainSources.of(
            "Sample.java",
            """
            String a = "log: an @thrillhousebot resolved comment";
            String b = "post: an @thrillhousebot resolved comment";
            """);
    var kept = new Kept("Sample.java", "log: an @thrillhousebot", LOG_LINE);
    var elsewhere = new Kept("Other.java", "log: an @thrillhousebot", LOG_LINE);

    assertEquals(List.of(true, false), Match.in(source).map(kept::covers).toList());
    assertEquals(List.of(false, false), Match.in(source).map(elsewhere::covers).toList());
  }

  /**
   * A second producer of the name can pick the product's name with no literal at all, from the
   * constants BotIdentity spells it out in, so only listed statements read them.
   */
  @Test
  void onlyListedStatementsReadTheShippedIdentityOutsideBotIdentity() throws IOException {
    var reads =
        MainSources.all().stream()
            .filter(source -> !"config/BotIdentity.java".equals(source.file()))
            .flatMap(
                source -> shippedIdentityReads(source).map(read -> source.file() + ": " + read))
            .toList();

    assertEquals(
        List.of(),
        reads.stream()
            .filter(read -> SHIPPED_READS.stream().noneMatch(kept -> kept.names(read)))
            .toList(),
        "take the bot's name from BotIdentity.displayName()");
    assertEquals(
        List.of(),
        SHIPPED_READS.stream().filter(kept -> reads.stream().noneMatch(kept::names)).toList(),
        "a listed read no longer matches anything");
  }

  @Test
  void theReadRuleFindsAProducerBuiltFromTheShippedIdentity() {
    var source =
        MainSources.of(
            "Sample.java",
            """
            class Sample {
              String name(BotIdentity identity) {
                var mention = identity.primaryMention();
                if (BotIdentity.DEFAULT_LOGINS.contains(mention + "[bot]")) {
                  return BotIdentity.DEFAULT_DISPLAY_NAME; // the shipped name
                }
                return identity.displayName();
              }
            }
            """);

    assertEquals(
        List.of(
            "if (BotIdentity.DEFAULT_LOGINS.contains(mention + \" \"))",
            "return BotIdentity.DEFAULT_DISPLAY_NAME"),
        shippedIdentityReads(source).toList());
  }

  /**
   * A mention is {@code @} and the installation's mention. One built from a name split off its
   * {@code @} ({@code "`@" + NAME}) slips past the spelling rule, so every literal ending in an
   * {@code @} is followed by a read of the mention, or listed.
   */
  @Test
  void everyMentionBuiltAfterAnAtReadsTheInstallationsMention() throws IOException {
    var joints = MainSources.all().stream().flatMap(BotNameSpellingTest::unreadMentions).toList();

    assertEquals(
        List.of(),
        joints.stream()
            .filter(joint -> KEPT_JOINTS.stream().noneMatch(kept -> kept.allows(joint)))
            .map(Joint::report)
            .toList(),
        "build a mention as @ and BotIdentity.primaryMention()");
    assertEquals(
        List.of(),
        KEPT_JOINTS.stream().filter(kept -> joints.stream().noneMatch(kept::allows)).toList(),
        "an exception no longer matches anything");
  }

  @Test
  void theAtRuleFindsAMentionThatDoesNotReadTheInstallations() {
    var source =
        MainSources.of(
            "Sample.java",
            """
            class Sample {
              static final String NAME = "ThrillhouseBot";
              static final String OPENING = "comment `@";
              String concatenated() {
                return "`@" + NAME + " review`";
              }
              String literal() {
                return "`@" + "thrillhousebot" + " review`";
              }
              String read(BotIdentity id) {
                return "`@" + id.primaryMention() + " review`";
              }
              String escaped(BotIdentity id) {
                return "`@" + MarkdownSafe.inlineCode(id.primaryMention()) + " review`";
              }
              void appended(StringBuilder sb, BotIdentity id) {
                sb.append("- @").append(id.primaryMention());
                sb.append('@').append("ThrillhouseBot");
                sb.append("reply @");
              }
              String formatted() {
                return "Reply `@%s review`".formatted(NAME);
              }
              String login(String login) {
                return "by @" + login + " on " + "\\u0040".concat(NAME);
              }
              boolean unchecked(String text) {
                return text.startsWith("@");
              }
            }
            """);

    assertEquals(
        List.of(
            "3 STORED",
            "5 CONCATENATED NAME",
            "8 CONCATENATED \"thrillhousebot\"",
            "18 APPENDED \"ThrillhouseBot\"",
            "19 UNFINISHED",
            "22 PLACEHOLDER",
            "25 CONCATENATED login",
            "25 CONCATENATED NAME"),
        unreadMentions(source).map(Joint::describe).toList());
  }

  /** An {@code @} the compiler joins to the brand is a mention, though the literal splits them. */
  @Test
  void anAtJoinedByATextBlockLineOrWrittenAsAnEscapeIsAMention() {
    var source =
        MainSources.of(
            "Sample.java",
            """
            class Sample {
              String continued = \"""
                  reply `@\\
                  ThrillhouseBot review`
                  \""";
              String escaped = "reply `\\u0040ThrillhouseBot review`";
            }
            """);

    assertEquals(
        List.of("Sample.java:2 MENTION", "Sample.java:6 MENTION"),
        Match.in(source).map(match -> match.where() + " " + match.spelling()).toList());
  }

  /**
   * A second producer of the name would upper-case a mention, as {@link BotIdentity#displayName()}
   * does for a custom slug.
   */
  @Test
  void noSourceButBotIdentityUpperCasesAMention() throws IOException {
    assertEquals(
        List.of(),
        MainSources.all().stream()
            .filter(source -> !"config/BotIdentity.java".equals(source.file()))
            .flatMap(BotNameSpellingTest::upperCasedMentions)
            .toList(),
        "take the bot's name from BotIdentity.displayName()");
  }

  /**
   * A helper that upper-cases its parameter hides the upper-casing from the statement calling it.
   */
  @Test
  void everyMethodThatReturnsAStringParameterUpperCasedIsListed() throws IOException {
    var found =
        MainSources.all().stream()
            .filter(source -> !"config/BotIdentity.java".equals(source.file()))
            .flatMap(BotNameSpellingTest::upperCasingHelpers)
            .sorted()
            .toList();

    assertEquals(
        UPPER_CASING_HELPERS.stream()
            .map(kept -> kept.file() + "#" + kept.fragment())
            .sorted()
            .toList(),
        found,
        "list a method that upper-cases a String parameter, with what it upper-cases");
  }

  @Test
  void aHelperReturnsAStringParameterUpperCased() {
    var source =
        MainSources.of(
            "Sample.java",
            """
            class Sample {
              static String capitalized(String text) {
                return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
              }
              static boolean matches(String association) {
                return SET.contains(association.toUpperCase(Locale.ROOT));
              }
              static String untouched(String text) {
                return text.strip();
              }
            }
            """);

    assertEquals(List.of("Sample.java#capitalized"), upperCasingHelpers(source).toList());
  }

  @Test
  void theUpperCasingRuleReadsParametersFieldsLoginsAndHelpers() {
    var source =
        """
        class Sample {
          private final String label;
          Sample(BotIdentity identity) {
            this.label = identity.primaryMention();
          }
          static String name(String mention) {
            return Character.toUpperCase(mention.charAt(0)) + mention.substring(1);
          }
          String shout() {
            return label.toUpperCase(Locale.ROOT);
          }
          static String login(BotIdentity id) {
            return id.logins().iterator().next().toUpperCase(Locale.ROOT);
          }
          static String helped(BotIdentity id) {
            return ReviewResult.capitalize(id.primaryMention());
          }
          static String risk(String level) {
            return level.toUpperCase(Locale.ROOT);
          }
        }
        """;

    assertEquals(
        List.of(
            "Sample.java: return Character.toUpperCase(mention.charAt(0)) + mention.substring(1)",
            "Sample.java: return label.toUpperCase(Locale.ROOT)",
            "Sample.java: return id.logins().iterator().next().toUpperCase(Locale.ROOT)",
            "Sample.java: return ReviewResult.capitalize(id.primaryMention())"),
        upperCasedMentions(MainSources.of("Sample.java", source)).toList());
  }

  @Test
  void theUpperCasingRuleFollowsAMentionIntoAVariable() {
    var source =
        """
        class Sample {
          String name(BotIdentity identity) {
            var mention = identity.primaryMention();
            return Character.toUpperCase(mention.charAt(0)) + mention.substring(1);
          }
          String shout(BotIdentity identity) {
            return identity.mentionNames().get(0).toUpperCase(Locale.ROOT); // primaryMention()
          }
          String risk(String level) {
            return level.toUpperCase(Locale.ROOT) + " (primaryMention())";
          }
        }
        """;

    assertEquals(
        List.of(
            "Sample.java: return Character.toUpperCase(mention.charAt(0)) + mention.substring(1)",
            "Sample.java: return identity.mentionNames().get(0).toUpperCase(Locale.ROOT)"),
        upperCasedMentions(MainSources.of("Sample.java", source)).toList());
  }

  @Test
  void everyNameOnACensusedSurfaceIsTheInstallationsOwn() {
    assertEquals(
        List.of(),
        CENSUS_LOGINS.stream()
            .map(BotIdentity::of)
            .flatMap(identity -> SURFACES.stream().flatMap(surface -> surface.census(identity)))
            .toList());
  }

  /** Under a custom login the product's name is allowed only in a machine form or a fixed form. */
  @Test
  void theCensusTellsTheInstallationsNamesFromAnyOther() {
    var acme = BotIdentity.of("acme-reviewer[bot]");
    var fixed = "**ThrillhouseBot review could not be completed.**";
    var text =
        "**Acme-reviewer** or **Thrillhousebot**, `@acme-reviewer review` or `@Acme-reviewer"
            + " review`, <b>ThrillhouseBot</b>, "
            + fixed
            + " the `thrillhousebot:findings` line, https://devops-thiago.github.io/ThrillhouseBot/"
            + " and X-Thrillhousebot-Event";

    assertEquals(
        List.of(
            "Acme-reviewer allowed",
            "Thrillhousebot flagged",
            "@acme-reviewer allowed",
            "@Acme-reviewer flagged",
            "ThrillhouseBot flagged",
            "ThrillhouseBot allowed",
            "thrillhousebot allowed",
            "ThrillhouseBot allowed",
            "X-Thrillhousebot-Event allowed"),
        Token.in(text, acme).stream()
            .map(
                token ->
                    (token.mentioned() ? "@" : "")
                        + token.word()
                        + (token.allowed(acme, List.of(fixed)) ? " allowed" : " flagged"))
            .toList());
  }

  /** How the brand is spelt where a match of {@link #BRAND} starts. */
  enum Spelling {
    /** After an {@code @}: posted text takes a mention from the installation's logins. */
    MENTION,
    /**
     * A shipped identity written out: a default login, or a default slug in any case as the whole
     * literal, the product's name among them. A second producer of the name compares a mention with
     * these, so each one is listed.
     */
    IDENTITY,
    /** Exactly the product's name. */
    NAME,
    /** The celebration line of a clean review. */
    TAGLINE,
    /**
     * A {@link BotNameSpellingTest#MACHINE_FORM}, a webhook header or an address under {@code
     * /ThrillhouseBot}.
     */
    MACHINE,
    /** Anything else, such as {@code Thrillhousebot} or {@code THRILLHOUSEBOT} in prose. */
    OTHER
  }

  static Spelling spellingAt(String text, int at) {
    var before = charBefore(text, at);
    if (before == '@') {
      return Spelling.MENTION;
    }
    if (isWordCharacter(before)) {
      return Spelling.OTHER;
    }
    if (isShippedIdentity(text, at)) {
      return Spelling.IDENTITY;
    }
    if (text.startsWith(TAGLINE, at - TAGLINE_BRAND)) {
      return Spelling.TAGLINE;
    }
    if (isMachineForm(text, at, before)) {
      return Spelling.MACHINE;
    }
    return isName(text, at) ? Spelling.NAME : Spelling.OTHER;
  }

  /**
   * The character the compiler puts before {@code at}: a text block's line that ends in a backslash
   * is joined to the next one with its indent, and {@code \\u0040} is an {@code @}.
   */
  private static char charBefore(String text, int at) {
    var joined = at;
    while (joined > 0 && (text.charAt(joined - 1) == ' ' || text.charAt(joined - 1) == '\t')) {
      joined--;
    }
    var end = joined > 0 && text.charAt(joined - 1) == '\n' ? joined - 1 : -1;
    if (end > 0 && text.charAt(end - 1) == '\r') {
      end--;
    }
    var before = end > 0 && escapes(text, end - 1) ? end - 1 : at;
    if (text.startsWith("\\u0040", before - 6) && escapes(text, before - 6)) {
      return '@';
    }
    return before == 0 ? ' ' : text.charAt(before - 1);
  }

  /** Whether the backslash at {@code index} starts an escape: one of an odd run of them. */
  private static boolean escapes(String text, int index) {
    var start = index;
    while (start > 0 && text.charAt(start - 1) == '\\') {
      start--;
    }
    return text.charAt(index) == '\\' && (index - start) % 2 == 0;
  }

  /** A default login at {@code at}, or a default slug in any case that is all of {@code text}. */
  private static boolean isShippedIdentity(String text, int at) {
    return BotIdentity.DEFAULT_LOGINS.stream()
        .anyMatch(
            login ->
                text.regionMatches(true, at, login, 0, login.length())
                    || at == 0
                        && text.length() == login.length() - BOT_SUFFIX.length()
                        && login.regionMatches(true, 0, text, 0, text.length()));
  }

  private static boolean isMachineForm(String text, int at, char before) {
    return MACHINE_FORM.matcher(text).region(at, text.length()).lookingAt()
        || isMarkerOpening(text, at)
        || isBranchPath(text, at, before)
        || isHeader(text, at)
        || before == '/' && text.startsWith(PRODUCT_NAME + "/", at);
  }

  /** {@code <!-- thrillhousebot:} or {@code <!-- /thrillhousebot:} ending the literal. */
  private static boolean isMarkerOpening(String text, int at) {
    return text.length() == at + MARKER_SLUG.length()
        && text.startsWith(MARKER_SLUG, at)
        && (text.startsWith("<!-- ", at - 5) || text.startsWith("<!-- /", at - 6));
  }

  /** The {@code thrillhousebot/} branch namespace, alone or as a segment before a placeholder. */
  private static boolean isBranchPath(String text, int at, char before) {
    var end = at + BRANCH_NAMESPACE.length();
    return text.startsWith(BRANCH_NAMESPACE, at)
        && (at == 0 || before == '/')
        && (end == text.length() || text.charAt(end) == '{');
  }

  private static boolean isHeader(String text, int at) {
    var end = at - 2 + HEADER_PREFIX.length();
    return text.startsWith(HEADER_PREFIX, at - 2)
        && end < text.length()
        && Character.isUpperCase(text.charAt(end));
  }

  private static boolean isName(String text, int at) {
    var end = at + PRODUCT_NAME.length();
    return text.startsWith(PRODUCT_NAME, at)
        && (end == text.length() || !isNameCharacter(text.charAt(end)));
  }

  private static boolean isWordCharacter(char character) {
    return Character.isLetterOrDigit(character) || character == '_';
  }

  private static boolean isNameCharacter(char character) {
    return isWordCharacter(character) || character == '-';
  }

  /** Whether {@code fragment} occurs in {@code text} around all of {@code [start, end)}. */
  private static boolean spans(String text, String fragment, int start, int end) {
    for (var from = text.indexOf(fragment); from >= 0; from = text.indexOf(fragment, from + 1)) {
      if (from <= start && end <= from + fragment.length()) {
        return true;
      }
    }
    return false;
  }

  private static String excerpt(String text, int start, int end) {
    return text.substring(Math.max(0, start - 30), Math.min(text.length(), end + 30))
        .replace("\n", "\\n");
  }

  /** One match of {@link #BRAND} in a literal of {@code source}, {@code at} in its text. */
  record Match(MainSources.Source source, MainSources.Literal literal, int at) {

    static Stream<Match> in(MainSources.Source source) {
      return source.literals().stream()
          .flatMap(
              literal ->
                  BRAND
                      .matcher(literal.text())
                      .results()
                      .map(result -> new Match(source, literal, result.start())));
    }

    Spelling spelling() {
      return spellingAt(literal.text(), at);
    }

    boolean needsListing() {
      var spelling = spelling();
      return spelling == Spelling.MENTION
          || spelling == Spelling.IDENTITY
          || spelling == Spelling.OTHER;
    }

    /** Where an exception must reach in the file: the whole literal of a shipped identity. */
    int start() {
      return spelling() == Spelling.IDENTITY ? literal.start() : literal.textStart() + at;
    }

    int end() {
      return spelling() == Spelling.IDENTITY
          ? literal.end()
          : literal.textStart() + at + BRAND_LENGTH;
    }

    String where() {
      return literal.file() + ":" + literal.line();
    }

    String report() {
      return where() + " " + spelling() + ": " + excerpt(literal.text(), at, at + BRAND_LENGTH);
    }
  }

  /**
   * A spelling kept as it is written: the file that holds it, as {@link MainSources} names it, a
   * fragment of the file around it, and the reason it stays.
   */
  record Kept(String file, String fragment, String reason) {

    /** Whether this lists {@code joint}: by its operand, or by the code around it with none. */
    boolean allows(Joint joint) {
      return file.equals(joint.literal().file())
          && (joint.operand().isEmpty()
              ? spans(joint.source().text(), fragment, joint.start(), joint.end())
              : joint.operand().equals(fragment));
    }

    /** Whether {@code read}, a file's name and one of its statements, is this one. */
    boolean names(String read) {
      return read.equals(file + ": " + fragment);
    }

    boolean covers(Match match) {
      return file.equals(match.literal().file())
          && spans(match.source().text(), fragment, match.start(), match.end());
    }
  }

  /** How a literal ending in an {@code @} is joined to what follows it. */
  enum Joining {
    /** {@code "@" + x}, or {@code "@".concat(x)}. */
    CONCATENATED,
    /** {@code append("@").append(x)}. */
    APPENDED,
    /** {@code append("@")} with no append after it. */
    UNFINISHED,
    /** {@code X = "@";} or {@code return "@";}: what follows it is joined elsewhere. */
    STORED,
    /** A placeholder right after the {@code @} of a code span, filled in elsewhere. */
    PLACEHOLDER
  }

  /**
   * A mention built after an {@code @} with no read of the installation's mention: its operand, or
   * with none, where in the file an exception must reach, the whole literal or the placeholder.
   */
  record Joint(
      MainSources.Source source,
      MainSources.Literal literal,
      Joining joining,
      String operand,
      int start,
      int end) {

    static Joint of(MainSources.Source source, MainSources.Literal literal, Joining joining) {
      return new Joint(source, literal, joining, "", literal.start(), literal.end());
    }

    String describe() {
      return literal.line() + " " + joining + (operand.isEmpty() ? "" : " " + operand);
    }

    String report() {
      return literal.file() + ":" + describe();
    }
  }

  /** Each mention {@code source} builds after an {@code @} that does not read the mention. */
  static Stream<Joint> unreadMentions(MainSources.Source source) {
    return source.literals().stream()
        .map(literal -> jointOf(source, literal))
        .flatMap(Optional::stream)
        .filter(joint -> !MENTION_OPERAND.matcher(joint.operand()).matches());
  }

  private static Optional<Joint> jointOf(MainSources.Source source, MainSources.Literal literal) {
    var placeholder = PLACEHOLDER_AFTER_AT.matcher(literal.text());
    if (placeholder.find()) {
      var start = literal.textStart() + placeholder.start();
      return Optional.of(
          new Joint(
              source,
              literal,
              Joining.PLACEHOLDER,
              "",
              start,
              start + placeholder.end() - placeholder.start()));
    }
    if (!literal.text().endsWith("@") && !ESCAPED_AT_END.matcher(literal.text()).find()) {
      return Optional.empty();
    }
    var code = source.code();
    var next = blanksFrom(code, literal.end());
    if (code.startsWith("+", next)) {
      return Optional.of(joint(source, literal, Joining.CONCATENATED, next + 1));
    }
    if (code.startsWith(".concat(", next)) {
      return Optional.of(joint(source, literal, Joining.CONCATENATED, next + ".concat(".length()));
    }
    if (isAppended(code, literal.start())) {
      var after = code.startsWith(")", next) ? blanksFrom(code, next + 1) : next;
      return Optional.of(
          code.startsWith(APPEND, after)
              ? joint(source, literal, Joining.APPENDED, after + APPEND.length())
              : Joint.of(source, literal, Joining.UNFINISHED));
    }
    return code.startsWith(";", next)
        ? Optional.of(Joint.of(source, literal, Joining.STORED))
        : Optional.empty();
  }

  private static Joint joint(
      MainSources.Source source, MainSources.Literal literal, Joining joining, int from) {
    var operand = operandAt(source, blanksFrom(source.code(), from));
    return new Joint(source, literal, joining, operand, literal.start(), literal.end());
  }

  /** Whether the literal at {@code start} is the argument of an {@code append(} call. */
  private static boolean isAppended(String code, int start) {
    var end = start;
    while (end > 0 && Character.isWhitespace(code.charAt(end - 1))) {
      end--;
    }
    return code.startsWith(APPEND.substring(1), end - APPEND.length() + 1);
  }

  /**
   * The operand of the expression at {@code from} as written, without blanks: a literal, or code up
   * to the next operator, comma or closing bracket outside brackets of its own.
   */
  private static String operandAt(MainSources.Source source, int from) {
    var code = source.code();
    if (from < code.length() && (code.charAt(from) == '"' || code.charAt(from) == '\'')) {
      return source.literals().stream()
          .filter(literal -> literal.start() == from)
          .map(literal -> source.text().substring(literal.start(), literal.end()))
          .findFirst()
          .orElse("");
    }
    var depth = 0;
    var end = from;
    while (end < code.length() && (depth > 0 || OPERAND_END.indexOf(code.charAt(end)) < 0)) {
      var character = code.charAt(end);
      if (character == '(' || character == '[') {
        depth++;
      } else if (character == ')' || character == ']') {
        depth--;
      }
      end++;
    }
    return WHITESPACE.matcher(code.substring(from, end)).replaceAll("");
  }

  private static int blanksFrom(String code, int from) {
    var at = from;
    while (at < code.length() && Character.isWhitespace(code.charAt(at))) {
      at++;
    }
    return at;
  }

  /** Each statement of {@code source} that reads the shipped identity, as one line. */
  static Stream<String> shippedIdentityReads(MainSources.Source source) {
    return statements(source).filter(statement -> SHIPPED_READ.matcher(statement).find());
  }

  /** The statements of {@code source}'s code, each on one line, literals blanked between quotes. */
  private static Stream<String> statements(MainSources.Source source) {
    return STATEMENT_END
        .splitAsStream(source.code())
        .map(statement -> WHITESPACE.matcher(statement.strip()).replaceAll(" "))
        .filter(statement -> !statement.isEmpty());
  }

  /** Each method of {@code source} that returns a String parameter upper-cased, as file#name. */
  static Stream<String> upperCasingHelpers(MainSources.Source source) {
    var code = source.code();
    return STRING_METHOD
        .matcher(code)
        .results()
        .filter(method -> upperCasesAParameter(method.group(2), body(code, method.end() - 1)))
        .map(method -> source.file() + "#" + method.group(1));
  }

  private static boolean upperCasesAParameter(String parameters, String body) {
    var names =
        STRING_PARAMETER
            .matcher(parameters)
            .results()
            .map(parameter -> wordPattern(parameter.group(1)))
            .toList();
    return STATEMENT_END
        .splitAsStream(body)
        .filter(statement -> UPPER_CASING.matcher(statement).find())
        .anyMatch(statement -> names.stream().anyMatch(name -> name.matcher(statement).find()));
  }

  /** What stands between the brace at {@code open} and the brace that closes it. */
  private static String body(String code, int open) {
    var depth = 0;
    for (var at = open; at < code.length(); at++) {
      var character = code.charAt(at);
      if (character == '{') {
        depth++;
      } else if (character == '}' && --depth == 0) {
        return code.substring(open + 1, at);
      }
    }
    return code.substring(open + 1);
  }

  private static Pattern wordPattern(String word) {
    return Pattern.compile("\\b" + Pattern.quote(word) + "\\b");
  }

  /**
   * Each statement of {@code source} that upper-cases a mention, read directly or by a variable.
   */
  static Stream<String> upperCasedMentions(MainSources.Source source) {
    var mentions =
        Stream.concat(
                Stream.of(Pattern.compile(MENTION_READ), MENTION_NAME),
                MENTION_HOLDER
                    .matcher(source.code())
                    .results()
                    .map(holder -> wordPattern(holder.group(1))))
            .toList();
    return statements(source)
        .filter(statement -> UPPER_CASING_CALL.matcher(statement).find())
        .filter(
            statement -> mentions.stream().anyMatch(mention -> mention.matcher(statement).find()))
        .map(statement -> source.file() + ": " + statement);
  }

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
        while (start > 0 && isNameCharacter(text.charAt(start - 1))) {
          start--;
        }
        var end = matcher.end();
        while (end < text.length() && isNameCharacter(text.charAt(end))) {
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
          || fixedForms.stream().anyMatch(form -> spans(text, form, start, end));
    }

    /** Whether the token is a machine form: the brand opens it, or follows a header's "X-". */
    private boolean isMachineForm() {
      var brand = BRAND.matcher(text).region(start, end);
      if (!brand.find()) {
        return false;
      }
      var lead = text.substring(start, brand.start());
      return (lead.isEmpty() || "X-".equals(lead))
          && spellingAt(text, brand.start()) == Spelling.MACHINE;
    }

    String excerpt() {
      return BotNameSpellingTest.excerpt(text, start, end);
    }
  }

  /** The agent next steps block of a round that leaves one finding open with no thread. */
  private static String agentNextSteps(BotIdentity identity) {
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
  private static String summaryFooter(BotIdentity identity) {
    var round =
        new ReviewResult(
            List.of(), 0, 0, 0, 0, null, ReviewState.APPROVE, true, "", List.of(), List.of(), 0);
    var summary =
        new PrSummaryGenerator(configFor(identity)).generate(1, 1, 0, List.of(), null, round);
    return summary.substring(summary.indexOf(ReadBackMarkers.FOOTER));
  }

  /** The notice the publisher posts when a review fails. */
  private static String failureNotice(BotIdentity identity) {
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
