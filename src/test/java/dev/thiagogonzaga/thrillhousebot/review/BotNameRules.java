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

import static dev.thiagogonzaga.thrillhousebot.review.BotNameSpelling.BRAND;
import static dev.thiagogonzaga.thrillhousebot.review.BotNameSpelling.BRAND_LENGTH;
import static dev.thiagogonzaga.thrillhousebot.review.BotNameSpelling.excerpt;
import static dev.thiagogonzaga.thrillhousebot.review.BotNameSpelling.spans;
import static dev.thiagogonzaga.thrillhousebot.review.BotNameSpelling.spellingAt;

import dev.thiagogonzaga.thrillhousebot.review.BotNameSpelling.Spelling;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The rules {@link BotNameSpellingTest} holds the sources to, read through {@link MainSources}: how
 * a literal spells the brand, how a mention is built after an {@code @}, which statements read the
 * shipped identity or upper-case a mention, and how an exception lists what it keeps.
 */
final class BotNameRules {

  // Where two quantifiers below could take the same characters, they are possessive, so no
  // pattern backtracks over a run. The one lazy quantifier, in MENTION_NAME's look-ahead for
  // "mention" inside a name, stops at its first match and runs once per name. A run of spaces
  // after "throws" or of assignments with no semicolon made the earlier, backtracking forms take
  // time that grew with its square.

  /**
   * A call that upper-cases, {@code toUpperCase} or {@code toTitleCase} of {@code Character}, or a
   * reference to either, such as {@code String::toUpperCase}.
   */
  static final Pattern UPPER_CASING =
      Pattern.compile("\\bto(?:Upper|Title)Case\\s*+\\(|::\\s*+to(?:Upper|Title)Case\\b");

  /** A read of a mention or of the logins it comes from. */
  private static final Pattern MENTION_READ =
      Pattern.compile("\\b(?:primaryMention|mentionNames|logins|botLogins)\\s*+\\(\\s*+\\)");

  /** The name an assignment gives a value to, before an {@code =} that compares nothing. */
  private static final Pattern ASSIGNMENT = Pattern.compile("\\b(\\w++)\\s*+=(?!=)");

  /**
   * A name that says it holds a mention, such as a parameter {@code mention} or {@code botMention}.
   */
  private static final Pattern MENTION_NAME =
      Pattern.compile("\\b(?=[a-z])(?=\\w*?[mM]ention)\\w++(?!\\s*+\\()");

  /** A method that returns a String: its name and its parameters, up to its opening brace. */
  private static final Pattern STRING_METHOD =
      Pattern.compile("\\bString\\s++(\\w++)\\s*+\\(([^()]*+)\\)\\s*+(?:throws[\\w.,\\s]++)?\\{");

  private static final Pattern STRING_PARAMETER = Pattern.compile("\\bString\\s++(\\w++)");

  static final Pattern STATEMENT_END = Pattern.compile("[;{}]");

  /** What ends the run an assignment gives a mention in: a semicolon, never a brace. */
  private static final Pattern HOLDER_RUN_END = Pattern.compile(";");

  static final Pattern WHITESPACE = Pattern.compile("\\s+");

  /**
   * A reach for the shipped identity: a read of the constants BotIdentity spells it out in, an
   * identity built from no logins ({@code BotIdentity.from(null)}, {@code
   * BotIdentity.from(List.of())}, {@code BotIdentity.of()}, or built directly), or a BrandChrome
   * name given none, which falls back to the shipped name.
   */
  private static final Pattern SHIPPED_READ =
      Pattern.compile(
          "\\bDEFAULT_(?:LOGINS|DISPLAY_NAME)\\b"
              + "|\\bBotIdentity\\s*+\\.\\s*+(?:from\\s*+\\(\\s*+(?:null|List\\s*+\\.\\s*+of\\s*+\\(\\s*+\\))"
              + "|of\\s*+\\(\\s*+)\\)"
              + "|\\bnew\\s++BotIdentity\\s*+\\("
              + "|\\b(?:displayName|summaryHeading|summaryFooter)\\s*+\\(\\s*+(?:\\(\\s*+\\w++\\s*+\\)\\s*+)?null\\b"
              + "|\\bbotHeading\\s*+\\([^,()]*+,\\s*+(?:\\(\\s*+\\w++\\s*+\\)\\s*+)?null\\b");

  /** An operand that reads the installation's mention, as written or escaped for markdown. */
  private static final Pattern MENTION_OPERAND =
      Pattern.compile(
          "(?:\\w++(?:\\(\\))?\\.)*+primaryMention\\(\\)"
              + "|MarkdownSafe\\.\\w++\\((?:\\w++(?:\\(\\))?\\.)*+primaryMention\\(\\)\\)");

  /** A placeholder in a code span right after an {@code @}: {@code `@%s} or {@code `@{name}}. */
  private static final Pattern PLACEHOLDER_AFTER_AT = Pattern.compile("`@[%{]");

  private static final String APPEND = ".append(";

  /** What ends an operand outside brackets of its own. */
  private static final String OPERAND_END = "+,;?:)]}";

  /** An {@code @} written as a Unicode escape at the end of a literal. */
  private static final Pattern ESCAPED_AT_END = Pattern.compile("\\\\u++0040$");

  private BotNameRules() {}

  /**
   * One match of {@link BotNameSpelling#BRAND} in a literal of {@code source}, {@code at} in its
   * text.
   */
  record Match(MainSources.Source source, MainSources.Literal literal, int at) {

    static Stream<Match> in(MainSources.Source source) {
      return source.literals().stream()
          .flatMap(
              written ->
                  BRAND
                      .matcher(written.text())
                      .results()
                      .map(result -> new Match(source, written, result.start())));
    }

    Spelling spelling() {
      return spellingAt(literal.text(), at);
    }

    boolean needsListing() {
      var spelling = spelling();
      return spelling == Spelling.MENTION
          || spelling == Spelling.IDENTITY
          || spelling == Spelling.NAME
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

  /**
   * A call that upper-cases, by itself or through one of {@code helpers}, named by fragment: a call
   * to the helper or a method reference to it, such as {@code ReviewResult::capitalize}.
   */
  static Pattern upperCasingCall(List<Kept> helpers) {
    var names = helpers.stream().map(Kept::fragment).distinct().collect(Collectors.joining("|"));
    return Pattern.compile(
        UPPER_CASING.pattern() + "|\\b(?:" + names + ")\\s*+\\(|::\\s*+(?:" + names + ")\\b");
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

  /**
   * The variables and fields assigned before a read of a mention with no semicolon between them. A
   * brace does not part them, so a read in a switch, a lambda body or an array initializer gives
   * its holder too. Each run up to a semicolon is read once.
   */
  private static Stream<String> mentionHolders(MainSources.Source source) {
    return HOLDER_RUN_END
        .splitAsStream(source.code())
        .flatMap(
            run -> {
              var read = MENTION_READ.matcher(run);
              var lastRead = -1;
              while (read.find()) {
                lastRead = read.start();
              }
              var readAt = lastRead;
              return ASSIGNMENT
                  .matcher(run)
                  .results()
                  .filter(assignment -> assignment.end() <= readAt)
                  .map(assignment -> assignment.group(1));
            });
  }

  private static Pattern wordPattern(String word) {
    return Pattern.compile("\\b" + Pattern.quote(word) + "\\b");
  }

  /**
   * Each statement of {@code source} that upper-cases a mention, read directly or by a variable.
   */
  static Stream<String> upperCasedMentions(MainSources.Source source, Pattern upperCasingCall) {
    var mentions =
        Stream.concat(
                Stream.of(MENTION_READ, MENTION_NAME),
                mentionHolders(source).distinct().map(BotNameRules::wordPattern))
            .toList();
    return statements(source)
        .filter(statement -> upperCasingCall.matcher(statement).find())
        .filter(
            statement -> mentions.stream().anyMatch(mention -> mention.matcher(statement).find()))
        .map(statement -> source.file() + ": " + statement);
  }
}
