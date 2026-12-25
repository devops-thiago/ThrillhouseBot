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

import static dev.thiagogonzaga.thrillhousebot.review.BotNameRules.shippedIdentityReads;
import static dev.thiagogonzaga.thrillhousebot.review.BotNameRules.unreadMentions;
import static dev.thiagogonzaga.thrillhousebot.review.BotNameRules.upperCasedMentions;
import static dev.thiagogonzaga.thrillhousebot.review.BotNameRules.upperCasingCall;
import static dev.thiagogonzaga.thrillhousebot.review.BotNameRules.upperCasingHelpers;
import static dev.thiagogonzaga.thrillhousebot.review.BotNameSpelling.PRODUCT_NAME;
import static dev.thiagogonzaga.thrillhousebot.review.BotNameSpelling.TAGLINE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.review.BotNameCensus.Shows;
import dev.thiagogonzaga.thrillhousebot.review.BotNameCensus.Surface;
import dev.thiagogonzaga.thrillhousebot.review.BotNameCensus.Token;
import dev.thiagogonzaga.thrillhousebot.review.BotNameRules.Joint;
import dev.thiagogonzaga.thrillhousebot.review.BotNameRules.Kept;
import dev.thiagogonzaga.thrillhousebot.review.BotNameRules.Match;
import java.io.IOException;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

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
 *   <li>The display name has one producer, {@link BotIdentity#displayName()}. Outside BotIdentity,
 *       only the statements in {@link #SHIPPED_READS} reach the shipped identity in these forms: a
 *       read of {@code DEFAULT_LOGINS} or {@code DEFAULT_DISPLAY_NAME}; {@code
 *       BotIdentity.from(null)}, {@code BotIdentity.from(List.of())} or {@code BotIdentity.of()};
 *       {@code new BotIdentity(}; {@code displayName}, {@code summaryHeading} or {@code
 *       summaryFooter} given a literal {@code null}, cast or not, as first argument, or {@code
 *       botHeading} given one as second.
 *   <li>Outside BotIdentity, no statement upper-cases a mention: a {@code primaryMention()}, {@code
 *       mentionNames()}, {@code logins()} or {@code botLogins()} read, a variable assigned one with
 *       no semicolon between, or a name that says it holds a mention. Upper-casing is a call or a
 *       method reference to {@code toUpperCase}, {@code toTitleCase} or one of {@link
 *       #UPPER_CASING_HELPERS}, which lists every String method the test finds upper-casing one of
 *       its String parameters.
 *   <li>Every spelling of the brand in a string literal or text block is the tagline, a machine
 *       form in its shape, or an exception in {@link #KEPT} with its reason. The name {@code
 *       ThrillhouseBot} itself is an exception: a sentence names the bot by {@link
 *       BotIdentity#displayName()}, and only what every installation shares keeps the product's
 *       spelling. An {@code @} before the brand and a default slug or login written out are always
 *       exceptions.
 *   <li>A literal ending in an {@code @} that is concatenated or appended to an operand is joined
 *       to a read of {@link BotIdentity#primaryMention()}, as written or through a {@code
 *       MarkdownSafe} escape, or is in {@link #KEPT_JOINTS} with its reason. So is one stored with
 *       nothing joined to it, one appended with no append after it, and a placeholder right after
 *       an {@code @} in a code span.
 *   <li>On each surface in {@link #SURFACES}, rendered for both shipped logins and a custom one,
 *       every name is the installation's display name, {@code @} and its primary mention, a machine
 *       form or a fixed form of that surface. A custom login's slug written in another case, or
 *       with whitespace, a dot, an underscore, a hyphen or nothing between its words, is flagged;
 *       one joined by another character is not read.
 * </ol>
 *
 * <p>Known limits: what passes the rules, which the census catches only on the surfaces it renders.
 *
 * <ul>
 *   <li>An {@code @} from no literal: {@code String.valueOf('@')}, {@code (char) 64}, an octal
 *       escape.
 *   <li>An {@code @} literal passed to anything but {@code append} or {@code concat}, such as
 *       {@code String.join("", "@", name)}.
 *   <li>A placeholder after an {@code @} outside a code span, such as {@code "Reply @%s review"}.
 *   <li>A mention upper-cased by a format, such as {@code "%S".formatted(mention)}.
 *   <li>A brand built from pieces, such as {@code "Thrill" + "houseBot"}.
 *   <li>The shipped identity reached through a blank name or an empty list: {@code
 *       summaryHeading("")}, {@code summaryFooter(" ", ...)}, {@code BotIdentity.of("")}, {@code
 *       BotIdentity.from(Collections.emptyList())}.
 *   <li>A null that reaches it through a variable, a cast to a generic type or a call as first
 *       argument: {@code TriggerDetector()} passes {@code (List<String>) null}, and {@code
 *       botHeading(level(), null, ...)} passes.
 *   <li>A slug re-spelt with other letters or a split word, such as {@code acme-revewer}; the
 *       default slugs' machine forms, such as {@code thrillhouse_bot}, pass the census.
 *   <li>A custom slug joined by another character, such as {@code acme/reviewer}.
 *   <li>Upper-casing through a helper that returns no String, calls another helper or has
 *       parentheses in its parameter list, or of a mention passed from another file into a
 *       parameter not named like one.
 *   <li>A holder is known by its name across its file, so a variable of the same name is flagged
 *       too, and the upper-casing check costs holders times statements.
 *   <li>A {@link #KEPT} log-line exception keeps any text its fragment holds.
 *   <li>A name the census does not read: one escaped inside its word, such as Discord's {@code
 *       Acme\-reviewer}, and every text {@link #SURFACES} does not render.
 * </ul>
 */
class BotNameSpellingTest {

  /**
   * The methods that return one of their String parameters upper-cased, each with what it
   * upper-cases: given a mention, each would be a second producer of the name.
   */
  private static final List<Kept> UPPER_CASING_HELPERS =
      List.of(
          new Kept(
              "config/ModelEnvCheck.java",
              "inVariable",
              "a model's name in an environment variable"),
          new Kept(
              "config/ModelEnvCheck.java",
              "separatorInsensitive",
              "a variable's name compared without case or separators"),
          new Kept("review/CiFailureCitations.java", "folded", "a test name compared without case"),
          new Kept(
              "review/HedgedSentence.java",
              "capitalized",
              "the clause a cut leaves to open its sentence"),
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
  private static final Pattern UPPER_CASING_CALL = upperCasingCall(UPPER_CASING_HELPERS);

  private static final String LOG_LINE =
      "a log line, never posted, that names the comment as the shipped login writes it";

  private static final String READ_BACK =
      "the sentence earlier builds posted, which a later round reads back from their review bodies"
          + " word for word";

  private static final String METER = "the meter name, which dashboards and alerts read";

  private static final String PROMPT =
      "a model prompt, which is never posted and changes only with an evaluation run";

  private static final String PROMPT_OPENING = "You are ThrillhouseBot,";

  private static final String SHIPPED_HEADING =
      "the summary heading, the same on every installation, which a later round finds by exact"
          + " match";

  /**
   * The spellings kept as they are written, each with a fragment of its file around it. The
   * fragment of a default slug or login written out ({@link BotNameSpelling.Spelling#IDENTITY})
   * holds its whole literal, quotes included, and the code around it.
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
              "the tracer name, which traces are filed under"),
          new Kept(
              "review/PrSummaryGenerator.java",
              "SUMMARY_HEADING = \"## 🤖 ThrillhouseBot PR Summary\"",
              SHIPPED_HEADING),
          new Kept(
              "review/FollowUpDeltaSummary.java",
              "DELTA_TITLE = \"ThrillhouseBot — changes since",
              "the follow-up delta heading, the same on every installation, which isDeltaHeading"
                  + " finds by exact match"),
          new Kept(
              "review/ClosedFindingNames.java",
              "REVIEW_BODY_LEAD_IN = \"ThrillhouseBot closed \"",
              READ_BACK),
          new Kept(
              "review/OpenFindingNames.java",
              "REVIEW_BODY_LEAD_IN = \"ThrillhouseBot still lists \"",
              READ_BACK),
          new Kept(
              "review/ReviewResult.java",
              "\"ThrillhouseBot found no issues in this PR, but some checks",
              READ_BACK),
          new Kept(
              "review/ReviewResult.java",
              "\"ThrillhouseBot found no issues in this PR, but the CI status",
              READ_BACK),
          new Kept(
              "review/CheckRunManager.java",
              "CHECK_NAME = \"ThrillhouseBot Review\"",
              "the check run's name, which branch protection and CiStatusEvaluator match"),
          new Kept(
              "notification/ReviewNotifier.java",
              "\"ThrillhouseBot/\" + botVersion",
              "the User-Agent of the outgoing webhook, the same on every installation"),
          new Kept(
              "review/ReviewDiffFormatter.java",
              "this repository's ThrillhouseBot config",
              "names the product's configuration file, not the bot"),
          new Kept(
              "config/StartupConfigValidator.java",
              "\"ThrillhouseBot cannot start — required configuration",
              "the error the product logs when it cannot start, before it posts anything"),
          new Kept("review/ai/ChangelogAssistantPrompts.java", PROMPT_OPENING, PROMPT),
          new Kept("review/ai/DocGeneratorPrompts.java", PROMPT_OPENING, PROMPT),
          new Kept("review/ai/FixGeneratorPrompts.java", PROMPT_OPENING, PROMPT),
          new Kept("review/ai/PrDescribeAssistantPrompts.java", PROMPT_OPENING, PROMPT),
          new Kept("review/ai/PrImproveAssistantPrompts.java", PROMPT_OPENING, PROMPT),
          new Kept("review/ai/PrReviewPrompts.java", PROMPT_OPENING, PROMPT),
          new Kept("review/ai/ReplyAssistantPrompts.java", PROMPT_OPENING, PROMPT),
          new Kept("review/ai/UnitTestAssistantPrompts.java", PROMPT_OPENING, PROMPT));

  private static final String TEST_IDENTITY = "the identity of a constructor tests use";

  /** The statements outside BotIdentity that reach the shipped identity, each as one line. */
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
              "a heading or footer given no name"),
          new Kept(
              "review/PrSummaryGenerator.java",
              "this( new OptionalSections(diagramEnabled, LargePrNudge.DISABLED, mergeRisk), new"
                  + " SummaryLayout(true, Set.of(), 0), new SummaryRibbon(true, false),"
                  + " BotIdentity.from(null), BrandChrome.PLAIN, false)",
              TEST_IDENTITY),
          new Kept(
              "review/PrSummaryGenerator.java",
              "this( new OptionalSections(diagramEnabled, largePrNudge, MergeRiskSection.DISABLED),"
                  + " layout, ribbon, BotIdentity.from(null), brand, deepLinksEnabled)",
              TEST_IDENTITY),
          new Kept(
              "review/PrSummaryGenerator.java",
              "static final String ICON_SUMMARY_HEADING ="
                  + " BrandChrome.DEFAULT.summaryHeading((String) null)",
              SHIPPED_HEADING),
          new Kept(
              "review/PrSummaryGenerator.java",
              "sb.append(brand.summaryHeading((String) null)).append(\" \")",
              SHIPPED_HEADING),
          new Kept(
              "review/OutdatedOutputHider.java",
              "return Stream.of(BrandChrome.proseName(botIdentity), BotIdentity.DEFAULT_DISPLAY_NAME)"
                  + " .distinct() .toList()",
              "the name every notice carried before notices named the installation's bot, which"
                  + " the hider still matches"),
          new Kept(
              "webhook/CommentCommandService.java",
              "var effectiveIdentity = identity != null ? identity : BotIdentity.from(null)",
              "/help given no identity answers as the shipped logins"));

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

  private static final String SPELLING_FIX =
      "MENTION: build it as @ and BotIdentity.primaryMention(). IDENTITY, a default slug, login"
          + " or the product's name as a whole literal: take it from BotIdentity, or list the code"
          + " around the literal in KEPT. NAME or OTHER: write the name with"
          + " BotIdentity.displayName(), through BrandChrome.proseName in markdown prose. A"
          + " spelling that must stay as written goes in KEPT with its file, a fragment of the code"
          + " around it and the reason.";

  private static final String SHIPPED_READ_FIX =
      "take the bot's name from BotIdentity.displayName() and the logins from the configuration;"
          + " a statement that must reach the shipped identity goes in SHIPPED_READS, as the"
          + " failure reports it, with the reason";

  private static final String JOINT_FIX =
      "build a mention as @ and BotIdentity.primaryMention(); an @ before a user's login or"
          + " another name that is not the bot's goes in KEPT_JOINTS with its operand, or with no"
          + " operand the code around the literal, and the reason";

  private static final String CENSUS_FIX =
      "name the bot with BotIdentity.displayName() and mention it as @ and"
          + " BotIdentity.primaryMention(); a spelling every installation shares goes in the fixed"
          + " forms of the surface's row in SURFACES, and the row lists the sections it must hold";

  /** The logins each surface is rendered for: both shipped ones and a custom one. */
  private static final List<String> CENSUS_LOGINS =
      List.of("thrillhousebot[bot]", "thrillhouse-bot[bot]", "acme-reviewer[bot]");

  /**
   * The posted texts the census reads, each rendered through the code that posts it under every
   * login in {@link #CENSUS_LOGINS}: whole summary comments as the publisher posts them, the
   * failure notice, and the replies, notes and notices of {@link BotNameReplies}. A surface that
   * names the bot is added here.
   */
  private static final List<Surface> SURFACES =
      List.of(
          new Surface(
              "summary of a round with findings",
              BotNameCensus::findingsSummary,
              EnumSet.of(Shows.NAME, Shows.MENTION),
              List.of(PrSummaryGenerator.ICON_SUMMARY_HEADING),
              List.of(
                  SummaryRibbon.END,
                  AgentNextSteps.SECTION_HEADING,
                  "### Control-Flow Diagram",
                  "Merge Risk",
                  "Closed this round",
                  // The closed row names the bot as a mention behind its guard.
                  "Cleared by a maintainer's @" + MarkdownProse.MENTION_GUARD,
                  "[View session]",
                  ReadBackMarkers.FOOTER)),
          new Surface(
              "summary of a round with findings, without the agent block",
              BotNameCensus::findingsSummaryWithoutAgentBlock,
              EnumSet.of(Shows.NAME, Shows.MENTION),
              List.of(PrSummaryGenerator.ICON_SUMMARY_HEADING),
              List.of("### Things to double-check", "To clear an item that has no review thread")),
          new Surface(
              "summary of a clean round",
              BotNameCensus::cleanSummary,
              EnumSet.of(Shows.NAME, Shows.MENTION),
              List.of(PrSummaryGenerator.ICON_SUMMARY_HEADING, TAGLINE),
              List.of(
                  AgentNextSteps.SECTION_HEADING, "What was checked", LargePrNudge.NUDGE_HEADING)),
          new Surface(
              "failure notice",
              BotNameCensus::failureNotice,
              EnumSet.of(Shows.NAME, Shows.MENTION),
              List.of(),
              List.of()),
          new Surface(
              "command replies",
              BotNameReplies::commandReplies,
              EnumSet.of(Shows.NAME, Shows.MENTION),
              List.of(),
              List.of(
                  "| `/review` | Run a fresh review of this PR |",
                  "now paused on this PR",
                  "was not paused on this PR",
                  "resumed on this PR",
                  "finding threads to resolve",
                  "summary is already on this PR",
                  "output to post for this PR",
                  "finding thread (an inline review comment)",
                  "`/add-docs` is disabled on this",
                  "is paused on this PR. Comment `/resume`")),
          new Surface(
              "commands on a paused pull request",
              BotNameReplies::pausedReplies,
              EnumSet.of(Shows.NAME),
              List.of(),
              List.of("is paused on this PR. Comment `/resume`")),
          new Surface(
              "/resolve outcomes",
              BotNameReplies::resolveReplies,
              EnumSet.of(Shows.NAME),
              List.of(),
              List.of(
                  "more could not be resolved and stay(s) open",
                  "GitHub then refused to let this App resolve")),
          new Surface(
              "/learnings",
              BotNameReplies::learnings,
              EnumSet.of(Shows.NAME),
              List.of(),
              List.of("has no active learnings", "learnings for this repository")),
          new Surface(
              "suggestion commands",
              BotNameReplies::generatorReplies,
              EnumSet.of(Shows.NAME),
              List.of(),
              List.of(
                  "could not load this pull request to generate documentation",
                  "found no reviewable changes to improve",
                  "— suggested title & description",
                  "nothing to describe",
                  "nothing to draft a CHANGELOG entry from",
                  "warrants a new unit test",
                  "nothing to propose tests from",
                  "could not anchor it to the current diff",
                  "has no improvements to suggest")),
          new Surface(
              "/fix replies",
              BotNameReplies::fixReplies,
              EnumSet.of(Shows.NAME),
              List.of(),
              List.of(
                  "could not load this finding thread",
                  "This thread was not opened by",
                  "could not load this pull request to draft a fix",
                  "cannot open fix PRs for pull requests from a fork",
                  "could not draft a fix for this finding",
                  "`/fix` is disabled on this")),
          new Surface(
              "maintainer replies and notes",
              BotNameReplies::maintainerReplies,
              EnumSet.of(Shows.MENTION),
              List.of(),
              List.of(
                  "reply on this thread — this finding is no longer tracked as open",
                  "is not this thread's finding",
                  "a decline does not settle the finding by itself",
                  "so nothing will be cleared. Name each one",
                  "Clearing a finding takes write access",
                  "so nothing will be declined. Name each one",
                  "Declining a finding takes write access",
                  "so nothing will be cleared or declined. Name each one",
                  "Clearing or declining a finding takes write access",
                  "comment on the PR conversation — this finding is no longer tracked as open",
                  " resolved comment on the PR conversation.",
                  " declined comment on the PR conversation.",
                  " resolved reply on its review thread.")),
          new Surface(
              "dismissal reasons",
              BotNameReplies::dismissalReasons,
              EnumSet.of(Shows.NAME),
              List.of(),
              List.of("did not approve the pull request", "has not been reviewed yet")),
          new Surface(
              "chat headlines",
              BotNameReplies::chatHeadlines,
              EnumSet.of(Shows.NAME),
              List.of(),
              List.of(" review of <", " review of [", "*failed*", "**failed**")),
          new Surface(
              "labels",
              BotNameReplies::labels,
              EnumSet.of(Shows.NAME),
              List.of(),
              List.of("**Suggested labels:**", "Added by ")),
          new Surface(
              "file-level finding note",
              BotNameReplies::fileLevelNote,
              EnumSet.of(Shows.NAME),
              List.of(),
              List.of("_Filed on the file: ")),
          new Surface(
              "review bodies",
              BotNameReplies::reviewBodies,
              EnumSet.of(Shows.NAME, Shows.MENTION),
              List.of(),
              List.of(
                  "issue(s) not posted inline",
                  "lower-confidence item(s)",
                  "closed 1 previous finding(s) this round",
                  "still lists 1 previous finding(s) as open",
                  "found no issues in this PR",
                  "found no issues in this PR, but the CI status could not be read",
                  "GitHub refused the review post")),
          new Surface(
              "review bodies listing findings",
              BotNameReplies::listingBodies,
              EnumSet.of(Shows.NAME),
              List.of(),
              List.of(
                  "issue(s) GitHub accepted no review thread for",
                  "issue(s) whose inline threads were not published")),
          new Surface(
              "failure notices of a cut or oversized review",
              BotNameReplies::lengthFailureNotices,
              EnumSet.of(Shows.NAME),
              List.of(),
              List.of("cut on a length limit", "exceeds the model's context window")));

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
        SPELLING_FIX);
    assertEquals(
        List.of(),
        KEPT.stream().filter(kept -> listed.stream().noneMatch(kept::covers)).toList(),
        "take each exception that no longer matches anything out of KEPT, or fix its fragment");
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
   * A second producer of the name needs no literal: it can reach the shipped identity through the
   * constants BotIdentity spells it out in, an identity built from no logins, or a BrandChrome name
   * given none, in the forms the class comment lists, so only listed statements reach it.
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
        SHIPPED_READ_FIX);
    assertEquals(
        List.of(),
        SHIPPED_READS.stream().filter(kept -> reads.stream().noneMatch(kept::names)).toList(),
        "take each statement that no longer reads the shipped identity out of SHIPPED_READS, or"
            + " write it as the failure reports it");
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
              String footer(BotIdentity id) {
                var shipped = BrandChrome.displayName(null).equals(id.displayName());
                var fromNull = BotIdentity.from(null);
                var none = BotIdentity.of();
                var fromEmpty = BotIdentity.from(List.of());
                var built = new BotIdentity(Set.of());
                var heading = brand.summaryHeading((String) null);
                var named = brand.botHeading(2, null, "x");
                var footer = brand.summaryFooter((String) null, List.of());
                return shipped ? id.displayName() : id.primaryMention().replace('-', ' ');
              }
            }
            """);

    assertEquals(
        List.of(
            "if (BotIdentity.DEFAULT_LOGINS.contains(mention + \" \"))",
            "return BotIdentity.DEFAULT_DISPLAY_NAME",
            "var shipped = BrandChrome.displayName(null).equals(id.displayName())",
            "var fromNull = BotIdentity.from(null)",
            "var none = BotIdentity.of()",
            "var fromEmpty = BotIdentity.from(List.of())",
            "var built = new BotIdentity(Set.of())",
            "var heading = brand.summaryHeading((String) null)",
            "var named = brand.botHeading(2, null, \" \")",
            "var footer = brand.summaryFooter((String) null, List.of())"),
        shippedIdentityReads(source).toList());
  }

  /**
   * A mention is {@code @} and the installation's mention. One built from a name split off its
   * {@code @} ({@code "`@" + NAME}) slips past the spelling rule, so every literal ending in an
   * {@code @} is followed by a read of the mention, or listed.
   */
  @Test
  void everyMentionBuiltAfterAnAtReadsTheInstallationsMention() throws IOException {
    var joints = MainSources.all().stream().flatMap(BotNameRules::unreadMentions).toList();

    assertEquals(
        List.of(),
        joints.stream()
            .filter(joint -> KEPT_JOINTS.stream().noneMatch(kept -> kept.allows(joint)))
            .map(Joint::report)
            .toList(),
        JOINT_FIX);
    assertEquals(
        List.of(),
        KEPT_JOINTS.stream().filter(kept -> joints.stream().noneMatch(kept::allows)).toList(),
        "take each exception that no longer matches anything out of KEPT_JOINTS");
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
            .flatMap(source -> upperCasedMentions(source, UPPER_CASING_CALL))
            .toList(),
        "take the bot's name from BotIdentity.displayName() instead of upper-casing a mention:"
            + " outside BotIdentity no statement may upper-case one, so this has no table");
  }

  /**
   * A helper that upper-cases its parameter hides the upper-casing from the statement calling it.
   */
  @Test
  void everyMethodThatReturnsAStringParameterUpperCasedIsListed() throws IOException {
    var found =
        MainSources.all().stream()
            .filter(source -> !"config/BotIdentity.java".equals(source.file()))
            .flatMap(BotNameRules::upperCasingHelpers)
            .sorted()
            .toList();

    assertEquals(
        UPPER_CASING_HELPERS.stream()
            .map(kept -> kept.file() + "#" + kept.fragment())
            .sorted()
            .toList(),
        found,
        "list each method that returns a String parameter upper-cased in"
            + " UPPER_CASING_HELPERS with what it upper-cases, and take out each that is gone");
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
          static String spoken(String botMention) {
            return botMention.toUpperCase(Locale.ROOT);
          }
          String shout() {
            return label.toUpperCase(Locale.ROOT);
          }
          static String login(BotIdentity id) {
            return id.logins().iterator().next().toUpperCase(Locale.ROOT);
          }
          static String titled(ThrillhouseConfig config) {
            return Character.toTitleCase(config.github().botLogins().get(0).charAt(0)) + "x";
          }
          static String helped(BotIdentity id) {
            return ReviewResult.capitalize(id.primaryMention());
          }
          static String risk(String level) {
            return level.toUpperCase(Locale.ROOT);
          }
          static String compared(BotIdentity id, String other) {
            if (other == id.primaryMention()) {
              return "";
            }
            return other.toUpperCase(Locale.ROOT);
          }
        }
        """;

    // A comparison with a mention is no assignment, so compared() upper-cases no holder.
    assertEquals(
        List.of(
            "Sample.java: return Character.toUpperCase(mention.charAt(0)) + mention.substring(1)",
            "Sample.java: return botMention.toUpperCase(Locale.ROOT)",
            "Sample.java: return label.toUpperCase(Locale.ROOT)",
            "Sample.java: return id.logins().iterator().next().toUpperCase(Locale.ROOT)",
            "Sample.java: return Character.toTitleCase(config.github().botLogins().get(0).charAt(0))"
                + " + \" \"",
            "Sample.java: return ReviewResult.capitalize(id.primaryMention())"),
        upperCasedMentions(MainSources.of("Sample.java", source), UPPER_CASING_CALL).toList());
  }

  /**
   * Runs that a pattern of the rules could split many ways, one per pattern, each long enough that
   * the backtracking form takes seconds on it: STRING_METHOD's spaces after {@code throws}, the
   * holder rule's assignments with no semicolon and MENTION_NAME's name before a parenthesis.
   */
  static Stream<Arguments> longRuns() {
    return Stream.of(
        Arguments.of("spaces after throws", "String spaced() throws" + " ".repeat(65_536)),
        Arguments.of(
            "assignments with no semicolon", "String held = " + "a = ".repeat(32_768) + "b;"),
        Arguments.of(
            "a mention-like name before a parenthesis",
            "String named = s.toUpperCase(" + "mention".repeat(18_725) + "(b);"));
  }

  /** The rules read each file in time that grows with its length, so no run stalls them. */
  @ParameterizedTest(name = "{0}")
  @MethodSource("longRuns")
  void theRulesReadALongRunInLinearTime(String shape, String member) {
    var source = MainSources.of("Sample.java", "class Sample {\n  " + member + "\n}\n");

    assertTimeoutPreemptively(
        Duration.ofSeconds(2),
        () -> {
          upperCasingHelpers(source).toList();
          upperCasedMentions(source, UPPER_CASING_CALL).toList();
        },
        shape);
  }

  /** A mention read behind a brace, in a switch, a lambda body or an array, gives a holder. */
  @Test
  void theUpperCasingRuleFollowsAMentionAcrossBraces() {
    var source =
        """
        class Sample {
          String switched(BotIdentity id, int kind) {
            var tag = switch (kind) { case 1 -> id.primaryMention(); default -> "x"; };
            return tag.toUpperCase(Locale.ROOT);
          }
          String mapped(Optional<BotIdentity> id) {
            var word = id.map(i -> { return i.primaryMention(); }).orElse("");
            return word.toUpperCase(Locale.ROOT);
          }
          String listed(BotIdentity id) {
            String[] names = {id.primaryMention()};
            return names[0].toUpperCase(Locale.ROOT);
          }
        }
        """;

    assertEquals(
        List.of(
            "Sample.java: return tag.toUpperCase(Locale.ROOT)",
            "Sample.java: return word.toUpperCase(Locale.ROOT)",
            "Sample.java: return names[0].toUpperCase(Locale.ROOT)"),
        upperCasedMentions(MainSources.of("Sample.java", source), UPPER_CASING_CALL).toList());
  }

  /**
   * A method reference upper-cases as a call does, to {@code toUpperCase} or to a listed helper, in
   * a statement or in a helper's body.
   */
  @Test
  void theUpperCasingRuleReadsAMethodReference() {
    var source =
        MainSources.of(
            "Sample.java",
            """
            class Sample {
              static String shout(BotIdentity id) {
                return Optional.of(id.primaryMention()).map(String::toUpperCase).orElse("");
              }
              static String loud(String text) {
                return Optional.of(text).map(String::toUpperCase).orElseThrow();
              }
              static String helped(BotIdentity id) {
                return Optional.of(id.primaryMention()).map(ReviewResult::capitalize).orElse("");
              }
              static int titled(BotIdentity id) {
                return id.primaryMention().codePoints().map(Character::toTitleCase).sum();
              }
            }
            """);

    assertEquals(
        List.of(
            "Sample.java: return Optional.of(id.primaryMention()).map(String::toUpperCase)"
                + ".orElse(\"\")",
            "Sample.java: return Optional.of(id.primaryMention()).map(ReviewResult::capitalize)"
                + ".orElse(\"\")",
            "Sample.java: return id.primaryMention().codePoints().map(Character::toTitleCase).sum()"),
        upperCasedMentions(source, UPPER_CASING_CALL).toList());
    assertEquals(List.of("Sample.java#loud"), upperCasingHelpers(source).toList());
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
        upperCasedMentions(MainSources.of("Sample.java", source), UPPER_CASING_CALL).toList());
  }

  @Test
  void everyNameOnACensusedSurfaceIsTheInstallationsOwn() {
    assertEquals(
        List.of(),
        CENSUS_LOGINS.stream()
            .map(BotIdentity::of)
            .flatMap(identity -> SURFACES.stream().flatMap(surface -> surface.census(identity)))
            .toList(),
        CENSUS_FIX);
  }

  /**
   * A login whose slug has no letter or digit splits into no words; the census then looks for the
   * slug as written, and returns.
   */
  @Test
  void theCensusReadsASlugWithNoLetterOrDigitAsWritten() {
    var text = "ask -bot- and _ here";

    assertEquals(
        List.of("-bot-", "_"),
        assertTimeoutPreemptively(
            Duration.ofSeconds(2),
            () ->
                Stream.of("-[bot]", "_[bot]")
                    .map(BotIdentity::of)
                    .flatMap(identity -> Token.in(text, identity).stream())
                    .map(Token::word)
                    .toList()));
  }

  /**
   * Under a custom login the product's name is allowed only in a machine form or a fixed form, and
   * the login's slug written in another case, or with whitespace, a dot, an underscore, a hyphen or
   * nothing between its words, is no name of the installation's.
   */
  @Test
  void theCensusTellsTheInstallationsNamesFromAnyOther() {
    var acme = BotIdentity.of("acme-reviewer[bot]");
    var fixed = "**ThrillhouseBot review could not be completed.**";
    var text =
        "**Acme-reviewer** or **Thrillhousebot**, `@acme-reviewer review` or `@Acme-reviewer"
            + " review`, cleared by a maintainer's @&#8203;acme-reviewer resolved comment,"
            + " <b>ThrillhouseBot</b>, "
            + fixed
            + " the `thrillhousebot:findings` line, https://devops-thiago.github.io/ThrillhouseBot/"
            + " and X-Thrillhousebot-Event, reviewed by acme reviewer, acme_reviewer or AcmeReviewer,"
            + " acme.reviewer or ACME-REVIEWER";

    assertEquals(
        List.of(
            "Acme-reviewer allowed",
            "Thrillhousebot flagged",
            "@acme-reviewer allowed",
            "@Acme-reviewer flagged",
            "@acme-reviewer allowed",
            "ThrillhouseBot flagged",
            "ThrillhouseBot allowed",
            "thrillhousebot allowed",
            "ThrillhouseBot allowed",
            "X-Thrillhousebot-Event allowed",
            "acme reviewer flagged",
            "acme_reviewer flagged",
            "AcmeReviewer flagged",
            "acme.reviewer flagged",
            "ACME-REVIEWER flagged"),
        Token.in(text, acme).stream()
            .map(
                token ->
                    (token.mentioned() ? "@" : "")
                        + token.word()
                        + (token.allowed(acme, List.of(fixed)) ? " allowed" : " flagged"))
            .toList());
    // Known limits: a slug joined by another character or escaped inside its word is not read,
    // and the default slugs' machine forms pass however the slug is re-spelt in them.
    assertEquals(List.of(), Token.in("acme/reviewer", acme));
    assertEquals(List.of(), Token.in("Acme\\-reviewer review of", acme));
    var dashed = BotIdentity.of("thrillhouse-bot[bot]");
    assertEquals(
        List.of("thrillhouse_bot allowed", "thrillhouse allowed"),
        Token.in("thrillhouse_bot or thrillhouse.bot", dashed).stream()
            .map(
                token ->
                    token.word() + (token.allowed(dashed, List.of()) ? " allowed" : " flagged"))
            .toList());
  }
}
