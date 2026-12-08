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
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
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
 * answer. So this test holds three rules:
 *
 * <ol>
 *   <li>The display name has one producer, {@link BotIdentity#displayName()}, and no other source
 *       upper-cases a mention.
 *   <li>Every spelling of the brand in a string literal or text block under {@code src/main/java}
 *       is the name {@code ThrillhouseBot}, the tagline, a machine form the bot writes on every
 *       installation, or an exception in {@link #KEPT} with its reason. An {@code @} before the
 *       brand is always an exception. A literal is read on its own, as written.
 *   <li>On each surface in {@link #SURFACES}, rendered for both shipped logins and a custom one,
 *       every name is the installation's display name, {@code @} and its primary mention, a machine
 *       form or a fixed form of that surface.
 * </ol>
 */
class BotNameSpellingTest {

  /** The product's name, which the shipped logins are named by. */
  private static final String PRODUCT_NAME = "ThrillhouseBot";

  private static final Path MAIN_SOURCES = Path.of("src", "main", "java");

  /** Where the paths in {@link #KEPT} start. */
  private static final Path PACKAGE_ROOT =
      MAIN_SOURCES.resolve(Path.of("dev", "thiagogonzaga", "thrillhousebot"));

  private static final Pattern BRAND = Pattern.compile("thrillhouse", Pattern.CASE_INSENSITIVE);

  private static final int BRAND_LENGTH = "thrillhouse".length();

  private static final String TAGLINE = "Everything's coming up Thrillhouse!";

  /** Where the brand starts in {@link #TAGLINE}. */
  private static final int TAGLINE_BRAND = TAGLINE.lastIndexOf("Thrillhouse");

  /**
   * The machine forms, matched where the brand starts: a lower-case slug before a key, marker, path
   * or login separator or at the end of the literal, a metric or cookie name, an environment
   * variable, the fence around untrusted prompt data.
   */
  private static final Pattern MACHINE_FORM =
      Pattern.compile(
          "(?:thrillhousebot|thrillhouse-bot)(?:[.:/\\[]|\\z)"
              + "|thrillhouse[._]|THRILLHOUSEBOT_|THRILLHOUSEBOT-UNTRUSTED-DATA-");

  /** The opening of the outgoing webhook's headers, such as {@code X-Thrillhousebot-Event}. */
  private static final String HEADER_PREFIX = "X-Thrillhousebot-";

  /** A call that upper-cases: {@code toUpperCase}, or {@code toTitleCase} of {@code Character}. */
  private static final Pattern UPPER_CASING = Pattern.compile("\\bto(?:Upper|Title)Case\\s*\\(");

  /** A read of a mention: {@code primaryMention()} or {@code mentionNames()}. */
  private static final String MENTION_READ = "\\b(?:primaryMention|mentionNames)\\s*\\(\\s*\\)";

  /** A variable given a mention, such as {@code var mention = identity.primaryMention()}. */
  private static final Pattern MENTION_HOLDER =
      Pattern.compile("\\b(?:var|String)\\s+(\\w+)\\s*=[^;]*?" + MENTION_READ);

  private static final Pattern STATEMENT_END = Pattern.compile("[;{}]");

  private static final Pattern WHITESPACE = Pattern.compile("\\s+");

  private static final String LOG_LINE =
      "a log line, never posted, that names the comment as the shipped login writes it";

  private static final String READ_BACK =
      "the sentence earlier builds posted, which a later round reads back from their review bodies"
          + " word for word";

  /** The spellings kept as they are written, each with a fragment of the literal that holds it. */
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
              READ_BACK));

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
    var listed =
        mainSources().stream()
            .flatMap(source -> source.literals().stream())
            .flatMap(Match::in)
            .filter(Match::needsListing)
            .toList();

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
            "Sample.java:16 MACHINE",
            "Sample.java:17 TAGLINE",
            "Sample.java:18 MACHINE",
            "Sample.java:19 MACHINE"),
        literalsIn("Sample.java", source).stream()
            .flatMap(Match::in)
            .map(match -> match.where() + " " + match.spelling())
            .toList());
  }

  @Test
  void anExceptionCoversOnlyTheSpellingItsFragmentHolds() {
    var literals =
        literalsIn(
            "Sample.java",
            "String a = \"log: an @thrillhousebot resolved comment\";\n"
                + "String b = \"post: an @thrillhousebot resolved comment\";\n");
    var kept = new Kept("Sample.java", "log: an @thrillhousebot", LOG_LINE);
    var elsewhere = new Kept("Other.java", "log: an @thrillhousebot", LOG_LINE);

    assertEquals(
        List.of(true, false), literals.stream().flatMap(Match::in).map(kept::covers).toList());
    assertEquals(
        List.of(false, false),
        literals.stream().flatMap(Match::in).map(elsewhere::covers).toList());
  }

  /**
   * A second producer of the name would upper-case a mention, as {@link BotIdentity#displayName()}
   * does for a custom slug.
   */
  @Test
  void noSourceButBotIdentityUpperCasesAMention() throws IOException {
    assertEquals(
        List.of(),
        mainSources().stream()
            .filter(source -> !"config/BotIdentity.java".equals(source.file()))
            .flatMap(Scanned::upperCasedMentions)
            .toList(),
        "take the bot's name from BotIdentity.displayName()");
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
        scan("Sample.java", source).upperCasedMentions().toList());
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
    var before = at == 0 ? ' ' : text.charAt(at - 1);
    if (before == '@') {
      return Spelling.MENTION;
    }
    if (isWordCharacter(before)) {
      return Spelling.OTHER;
    }
    if (text.startsWith(TAGLINE, at - TAGLINE_BRAND)) {
      return Spelling.TAGLINE;
    }
    if (MACHINE_FORM.matcher(text).region(at, text.length()).lookingAt()
        || text.startsWith(HEADER_PREFIX, at - 2)
        || before == '/' && isName(text, at)) {
      return Spelling.MACHINE;
    }
    return isName(text, at) ? Spelling.NAME : Spelling.OTHER;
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

  /** A string literal or text block as written between its quotes, and the line it starts on. */
  record Literal(String file, int line, String text) {}

  /** One match of {@link #BRAND} in a literal. */
  record Match(Literal literal, int at) {

    static Stream<Match> in(Literal literal) {
      return BRAND
          .matcher(literal.text())
          .results()
          .map(result -> new Match(literal, result.start()));
    }

    Spelling spelling() {
      return spellingAt(literal.text(), at);
    }

    boolean needsListing() {
      var spelling = spelling();
      return spelling == Spelling.MENTION || spelling == Spelling.OTHER;
    }

    String where() {
      return literal.file() + ":" + literal.line();
    }

    String report() {
      return where() + " " + spelling() + ": " + excerpt(literal.text(), at, at + BRAND_LENGTH);
    }
  }

  /**
   * A spelling kept as it is written: the file under {@link #PACKAGE_ROOT} that holds it, a
   * fragment of its literal around it, and the reason it stays.
   */
  record Kept(String file, String fragment, String reason) {

    boolean covers(Match match) {
      return file.equals(match.literal().file())
          && spans(match.literal().text(), fragment, match.at(), match.at() + BRAND_LENGTH);
    }
  }

  /**
   * A source file as the rules read it: its string literals and text blocks, and its code with
   * every comment and literal blanked.
   */
  record Scanned(String file, List<Literal> literals, String code) {

    /** Each statement that upper-cases a mention, read directly or through a variable. */
    Stream<String> upperCasedMentions() {
      var reads =
          Stream.concat(
                  Stream.of(MENTION_READ),
                  MENTION_HOLDER
                      .matcher(code)
                      .results()
                      .map(holder -> "\\b" + Pattern.quote(holder.group(1)) + "\\b"))
              .map(Pattern::compile)
              .toList();
      return STATEMENT_END
          .splitAsStream(code)
          .filter(statement -> UPPER_CASING.matcher(statement).find())
          .filter(statement -> reads.stream().anyMatch(read -> read.matcher(statement).find()))
          .map(statement -> file + ": " + WHITESPACE.matcher(statement.strip()).replaceAll(" "));
    }
  }

  private static List<Scanned> mainSources() throws IOException {
    try (var files = Files.walk(MAIN_SOURCES)) {
      return files
          .filter(file -> file.toString().endsWith(".java"))
          .sorted()
          .map(file -> scan(nameOf(file), read(file)))
          .toList();
    }
  }

  private static String nameOf(Path file) {
    return PACKAGE_ROOT
        .relativize(file)
        .toString()
        .replace(file.getFileSystem().getSeparator(), "/");
  }

  private static String read(Path file) {
    try {
      return Files.readString(file);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Every string literal and text block of {@code source}; comments and characters skipped. */
  static List<Literal> literalsIn(String file, String source) {
    return scan(file, source).literals();
  }

  static Scanned scan(String file, String source) {
    var literals = new ArrayList<Literal>();
    var code = new StringBuilder(source.length());
    var line = 1;
    var at = 0;
    while (at < source.length()) {
      var end = endOfToken(source, at);
      if (end == at + 1) {
        code.append(source.charAt(at));
      } else {
        code.append(' ');
        if (source.charAt(at) == '"') {
          literals.add(new Literal(file, line, quoted(source, at, end)));
        }
      }
      line += newlines(source, at, end);
      at = end;
    }
    return new Scanned(file, literals, code.toString());
  }

  /** The offset just past the comment, literal or single character of code at {@code at}. */
  private static int endOfToken(String source, int at) {
    if (source.startsWith("//", at) || source.startsWith("/*", at)) {
      return endOfComment(source, at);
    }
    var character = source.charAt(at);
    return character == '"' || character == '\'' ? endOfLiteral(source, at) : at + 1;
  }

  private static int newlines(String source, int from, int to) {
    var count = 0;
    for (var index = from; index < to; index++) {
      if (source.charAt(index) == '\n') {
        count++;
      }
    }
    return count;
  }

  private static int endOfComment(String source, int start) {
    if (source.startsWith("//", start)) {
      var end = source.indexOf('\n', start);
      return end < 0 ? source.length() : end;
    }
    var end = source.indexOf("*/", start + 2);
    return end < 0 ? source.length() : end + 2;
  }

  /** The offset just past the string, text block or character literal starting at {@code start}. */
  private static int endOfLiteral(String source, int start) {
    var quote = source.charAt(start);
    var textBlock = source.startsWith("\"\"\"", start);
    var index = start + (textBlock ? 3 : 1);
    while (index < source.length()) {
      var character = source.charAt(index);
      if (character == '\\') {
        index += 2;
        continue;
      }
      if (textBlock && source.startsWith("\"\"\"", index)) {
        return index + 3;
      }
      if (!textBlock && character == quote) {
        return index + 1;
      }
      index++;
    }
    return source.length();
  }

  /** What stands between the quotes of the literal at {@code [start, end)}, as written. */
  private static String quoted(String source, int start, int end) {
    var quotes = source.startsWith("\"\"\"", start) ? 3 : 1;
    return source.substring(start + quotes, Math.max(start + quotes, end - quotes));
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
