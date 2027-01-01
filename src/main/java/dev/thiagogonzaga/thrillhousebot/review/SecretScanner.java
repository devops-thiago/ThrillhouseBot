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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Line-level secret detection for the deterministic security scan (#60): well-known credential
 * formats, private-key headers, JSON Web Tokens, and {@code password|secret|token|api_key = "..."}
 * assignments whose literal passes an entropy threshold. Regular expressions only, so it runs in
 * the native image with no extra dependency.
 *
 * <p>Every value is checked against a placeholder list before it is reported, because documentation
 * and sample configuration are full of token-shaped strings that are not credentials: AWS's own
 * sample key ends in {@code EXAMPLE}, and templates write {@code <your-token>}, {@code ${API_KEY}}
 * or {@code changeme}.
 *
 * <p>The matched value never leaves this class unredacted except through {@link Hit#literal()},
 * which the scan uses only to scrub the value out of other findings' text; titles and descriptions
 * are built from {@link #redact}.
 */
final class SecretScanner {

  /**
   * One detected value on a line.
   *
   * @param rule the rule that matched
   * @param literal the matched value — never logged, persisted or posted
   * @param keyName the assignment's key for {@link SecurityRule#GENERIC_SECRET}, otherwise {@code
   *     null}
   */
  record Hit(SecurityRule rule, String literal, String keyName) {}

  /** Characters of a known-format value shown before the ellipsis; its prefix names the format. */
  static final int REDACTED_PREFIX = 4;

  /**
   * Lines longer than this are skipped by the generic assignment rule, which is the one expression
   * with a keyword search inside a character run; the known-format rules still read them.
   */
  static final int MAX_GENERIC_LINE_LENGTH = 1000;

  /** Shortest literal the generic assignment rule considers. */
  static final int MIN_GENERIC_LENGTH = 8;

  private static final String TOKEN_START = "(?<![A-Za-z0-9_-])";
  private static final String TOKEN_END = "(?![A-Za-z0-9_-])";

  private static final Map<SecurityRule, Pattern> KNOWN_FORMATS = knownFormats();

  private static Map<SecurityRule, Pattern> knownFormats() {
    var formats = new LinkedHashMap<SecurityRule, Pattern>();
    formats.put(
        SecurityRule.AWS_ACCESS_KEY,
        Pattern.compile(TOKEN_START + "((?:AKIA|ASIA|ABIA|ACCA)[0-9A-Z]{16})" + TOKEN_END));
    formats.put(
        SecurityRule.GITHUB_TOKEN,
        Pattern.compile(
            TOKEN_START
                + "(gh[pousr]_[A-Za-z0-9]{36,251}|github_pat_[A-Za-z0-9]{22}_[A-Za-z0-9]{59})"
                + TOKEN_END));
    formats.put(
        SecurityRule.SLACK_TOKEN,
        Pattern.compile(TOKEN_START + "(xox[abposr]-\\d{1,13}-[A-Za-z0-9-]{16,})" + TOKEN_END));
    formats.put(
        SecurityRule.GOOGLE_API_KEY,
        Pattern.compile(TOKEN_START + "(AIza[0-9A-Za-z_-]{35})" + TOKEN_END));
    formats.put(
        SecurityRule.STRIPE_LIVE_KEY,
        Pattern.compile(TOKEN_START + "((?:sk|rk)_live_[0-9A-Za-z]{24,99})" + TOKEN_END));
    formats.put(
        SecurityRule.PRIVATE_KEY,
        Pattern.compile("(-----BEGIN (?:[A-Z0-9]+ ){0,3}PRIVATE KEY(?: BLOCK)?-----)"));
    formats.put(
        SecurityRule.JWT,
        Pattern.compile(
            TOKEN_START
                + "(eyJ[A-Za-z0-9_-]{8,}\\.eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{16,})"
                + TOKEN_END));
    return formats;
  }

  /** An npm access token, which the scan raises no finding for and the scrub hides (#1958). */
  private static final Pattern NPM_TOKEN =
      Pattern.compile(TOKEN_START + "(npm_[A-Za-z0-9]{36})" + TOKEN_END);

  /**
   * The formats that are a credential wherever they stand, for the scrub: every known one but the
   * private key, whose header is no secret.
   */
  private static final List<Pattern> TOKEN_FORMATS =
      Stream.concat(
              KNOWN_FORMATS.entrySet().stream()
                  .filter(format -> format.getKey() != SecurityRule.PRIVATE_KEY)
                  .map(Map.Entry::getValue),
              Stream.of(NPM_TOKEN))
          .toList();

  /** The words that mark a key as naming a credential. */
  static final String CREDENTIAL_WORD =
      "(?:password|passwd|secret|token|api[_-]?key"
          + "|access[_-]?key|private[_-]?key|client[_-]?secret)";

  /**
   * What a type annotation may put before its type name (#962): a pointer or optional mark ({@code
   * *}, {@code ?}), a {@code const} qualifier, then a slice or array bracket ({@code []}, {@code
   * [32]}, {@code [_]}, Zig's sentinel {@code [:0]} or {@code [40:0]}) with at most one more {@code
   * const} after it. Each part appears at most once, and the second {@code const} can only follow a
   * bracket, so no two parts compete for the same text.
   */
  private static final String TYPE_PREFIX =
      "(?:[*?]\\s{0,4})?(?:const\\s{1,4})?"
          + "(?:\\[[A-Za-z0-9_:]{0,20}+\\]\\s{0,4}(?:const\\s{1,4})?)?";

  /**
   * A type name after a {@code :} annotation: TypeScript {@code string}, Kotlin and Swift {@code
   * String} or {@code String?}, Python {@code str} or {@code Final[str]}, Rust {@code &str}, {@code
   * &'static str} or {@code &mut str}, and Zig {@code []const u8} or {@code *const [40:0]u8}
   * through {@link #TYPE_PREFIX}. One word at most 40 characters long, taken possessively like
   * every run in the rule, so a failed match gives nothing back and the rule stays linear.
   */
  private static final String ANNOTATED_TYPE =
      "&?(?:'[A-Za-z_]{1,20}\\s{1,4})?(?:mut\\s{1,4})?"
          + TYPE_PREFIX
          + "[A-Za-z_][A-Za-z0-9_.\\[\\]]{0,40}+\\??";

  /**
   * What a declaration may put between the key and the operator (#916): a C array suffix ({@code
   * API_TOKEN[]}, {@code API_TOKEN[41]}), a TypeScript optional mark, then either a {@code :} type
   * annotation (Rust, TypeScript, Kotlin, Scala, Swift, Python) or a whitespace-separated Go type
   * ({@code var apiToken string =}). A type written before the name — C {@code const char
   * *API_TOKEN}, Java {@code String apiToken} — needs nothing here, since the key is the last word
   * before the operator. Every part is optional and bounded.
   */
  private static final String DECLARATOR =
      "(?:\\[\\s{0,4}[A-Za-z0-9_]{0,40}+\\s{0,4}\\])?\\??[\"']?"
          + "(?:\\s{0,4}:\\s{0,4}"
          + ANNOTATED_TYPE
          + "|\\s{1,4}[A-Za-z_][A-Za-z0-9_.]{0,40}+)?";

  /**
   * {@code <key> = "<literal>"} and its YAML/JSON/Go/Ruby spellings, where the key names a
   * credential, with an optional {@link #DECLARATOR} between the key and the operator. The literal
   * must be quoted: an unquoted right-hand side is a variable or a call, which is where the
   * credential is supposed to come from.
   */
  private static final Pattern GENERIC_ASSIGNMENT =
      Pattern.compile(
          "(?i)([A-Za-z0-9_.-]{0,40}"
              + CREDENTIAL_WORD
              + "[A-Za-z0-9_.-]{0,40}+)"
              + DECLARATOR
              + "\\s*(?::=|=>|=|:)\\s*([\"'])([^\"'\\s]{"
              + MIN_GENERIC_LENGTH
              + ",256})\\2");

  /**
   * The looser shape the model-text scrub reads (#916): a credential word, then on the same line
   * the first {@code =} or {@code :} after it, then within 40 characters a quoted literal (double
   * or single quotes or backticks). It does not care what sits between the name and the operator or
   * between the operator and the quote ({@code &'static str = "…"}, {@code = b"…"}, {@code =
   * Some("…")}), so an assignment in a form the scan does not know still cannot be echoed. A
   * declaration with no {@code =} or {@code :} before the literal (Kotlin {@code by lazy { "…" }})
   * is outside it.
   */
  private static final Pattern ASSIGNED_LITERAL =
      Pattern.compile(
          "(?i)"
              + CREDENTIAL_WORD
              + "[^=:\\n]{0,60}+(?::=|=>|=|:)[^\"`\\n;]{0,40}?([\"'`])([^\"'`\\s]{"
              + MIN_GENERIC_LENGTH
              + ",256})\\1");

  /**
   * Every value a line assigns to a credential-named key, quoted or not (#926): the generic rule
   * reads only quoted literals, because an unquoted right-hand side is where the credential is
   * supposed to come from, but a model finding about {@code ENV API_TOKEN=${API_TOKEN}} is about
   * exactly that unquoted value. A {@code {{ template }}} value is read whole, spaces included. The
   * key (group 1) is any identifier; {@link #CREDENTIAL_KEY} decides whether it names a credential.
   */
  private static final Pattern ASSIGNED_VALUE =
      Pattern.compile(
          "([\\w.-]{1,80}+)[\"']?\\s{0,4}+(?::=|=>|=|:)\\s{0,4}+([\"'`]?)"
              + "(\\{\\{[^}\\n]{1,200}+}}|[^\\s\"'`,;]{1,256}+)\\2");

  /** A key that names a credential. */
  private static final Pattern CREDENTIAL_KEY = Pattern.compile("(?i)" + CREDENTIAL_WORD);

  /**
   * A bare reference, {@code $X} or {@code %X%}, which writes out nothing: {@link
   * #VARIABLE_REFERENCE}, and a form of {@link #REFERENCE}.
   */
  private static final String BARE_REFERENCE = "\\$[A-Za-z_]\\w{0,100}+|%[A-Za-z_]\\w{0,100}+%";

  /**
   * A value read from the environment or a template rather than written out (#926): {@code ${VAR}},
   * {@code ${VAR:-default}}, {@code $(command)} and {@code {{ template }}} here, and {@code $VAR}
   * and Windows {@code %VAR%} in {@link #VARIABLE_REFERENCE}. The whole value must be one such
   * reference.
   */
  private static final Pattern INTERPOLATION =
      Pattern.compile("\\$\\{[^}]{1,200}+}|\\$\\([^)]{1,200}+\\)|\\{\\{[^}]{1,200}+}}");

  private static final Pattern VARIABLE_REFERENCE = Pattern.compile(BARE_REFERENCE);

  /**
   * A GitHub expression that reads one variable of a context, with any spacing inside its braces
   * (#1631): {@code ${{ secrets.X }}}, {@code ${{ vars.X }}} or {@code ${{ env.X }}}. Group 1 is
   * the context, group 2 the variable.
   */
  private static final Pattern CONTEXT_REFERENCE =
      Pattern.compile("\\$\\{\\{\\s*+(secrets|vars|env)\\.([A-Za-z_]\\w{0,100}+)\\s*+}}");

  /**
   * The shell references a stand-in value copies a variable through, each with the variable as
   * group 1 (#1631): {@code ${X}}, {@code ${X:-…}} or {@code ${X:?…}} and their kin, {@code $X} and
   * {@code %X%}. Read from the start of the value, in this order.
   */
  private static final List<Pattern> COPIED_VARIABLE =
      List.of(
          Pattern.compile("\\$\\{([A-Za-z_]\\w{0,100}+)(?::?[-=?][^}]{0,200}+)?}"),
          Pattern.compile("\\$([A-Za-z_]\\w{0,100}+)"),
          Pattern.compile("%([A-Za-z_]\\w{0,100}+)%"));

  /**
   * A variable a shell reference names wherever it stands in a value (#1631): {@code ${X}}, {@code
   * ${X:-…}} and their kin by what opens them, {@code $X} and {@code %X%}; group 1 or group 2 is
   * the variable. The closing brace is not looked for, so each match reads a bounded run, and a
   * value an assignment cut at a blank still names the variable a reference in it opens with.
   */
  private static final Pattern NAMED_VARIABLE =
      Pattern.compile("\\$\\{?+([A-Za-z_]\\w{0,100}+)|%([A-Za-z_]\\w{0,100}+)%");

  /** A GitHub expression or a template, whose quoted strings are literals: {@link #REFERENCE}. */
  private static final String EXPRESSION_REFERENCE = "\\$?\\{\\{(?<quoting>.{0,400}?)}}";

  /** A shell reference, with the fallback it may write out: {@link #REFERENCE}. */
  private static final String FALLBACK_REFERENCE =
      "\\$\\{[A-Za-z_]\\w{0,100}+(?::?[-=?+](?<fallback>[^}\\n]{0,200}+))?}";

  /** A command whose output stands in: {@link #REFERENCE}. */
  private static final String COMMAND_REFERENCE = "\\$\\((?<command>[^)\\n]{0,400}+)\\)";

  /**
   * A reference that stands in for a value, each form with what it writes out itself (#1631): a
   * GitHub {@code ${{ … }}} expression or a {@code {{ … }}} template (group {@code quoting}, whose
   * quoted strings are literals), a shell reference with a fallback, {@code ${X:-…}} and its kin
   * (group {@code fallback}), a command, {@code $(…)} (group {@code command}), and a bare {@code
   * ${X}}, {@code $X} or {@code %X%}, which writes out nothing. Every run is bounded.
   */
  private static final Pattern REFERENCE =
      Pattern.compile(
          EXPRESSION_REFERENCE
              + "|"
              + FALLBACK_REFERENCE
              + "|"
              + COMMAND_REFERENCE
              + "|"
              + BARE_REFERENCE);

  /**
   * An assignment whose quoted value holds blanks, which {@link #ASSIGNED_VALUE} does not read;
   * group 1 is the key, group 3 the value.
   */
  private static final Pattern QUOTED_WITH_BLANKS =
      Pattern.compile(
          "([\\w.-]{1,80}+)[\"']?\\s{0,4}+(?::=|=>|=|:)\\s{0,4}+([\"'])"
              + "([^\\s\"']{0,256}+(?:\\s++[^\\s\"']{0,256}+)++)\\2");

  /**
   * A Dockerfile {@code ENV} instruction that parts its key from its value with a blank, the form
   * with no {@code =}; group 1 is the key, group 2 the value.
   */
  private static final Pattern ENV_SPACE_FORM =
      Pattern.compile("(?i)\\s*+ENV\\s++([^\\s=]{1,80}+)\\s++(.{1,1000}+)");

  /** A single- or double-quoted string; group 1 or group 2 is its content. */
  private static final Pattern QUOTED_STRING =
      Pattern.compile("'([^']{0,400}+)'|\"([^\"]{0,400}+)\"");

  /** What parts the values of a line: blanks and quotes. */
  private static final Pattern VALUE_BOUNDS = Pattern.compile("[\\s\"'`]+");

  /**
   * What a value is also cut into pieces at, each read on its own beside the whole: assignment and
   * list punctuation, brackets, and the {@code :} and {@code /} of a URL or a path, so a password
   * in a URL's user part is read apart from its scheme and its path. Marks a value often holds,
   * such as {@code @}, {@code #}, {@code ?} and {@code &}, do not cut it.
   */
  private static final Pattern VALUE_DELIMITERS =
      Pattern.compile("[\\s\"'`=,;:()\\[\\]{}<>|/\\\\]+");

  /**
   * The key and the operator a {@code KEY=value} or {@code KEY: value} run of a line opens with.
   */
  private static final Pattern KEY_PREFIX = Pattern.compile("[\\w.-]{1,80}+(?::=|=>|=|:)");

  /** What a run of a line that is a key ends with: {@code DB_PASS:}, {@code KEY=}. */
  private static final Pattern KEY_END = Pattern.compile("(?::|=|=>)$");

  /**
   * An upper-case variable a command line sets before its command ({@code NODE_OPTIONS=…}), the
   * only key read off a run that follows a key.
   */
  private static final Pattern VARIABLE_PREFIX = Pattern.compile("[A-Z_][A-Z0-9_]{0,100}+=");

  /** What an Amazon Resource Name opens with. */
  private static final Pattern ARN = Pattern.compile("(?i)arn:");

  /** An absolute path of short names, which a base64 value that opens with {@code /} is not. */
  private static final Pattern ABSOLUTE_PATH =
      Pattern.compile("[~.]{0,2}+(?:/[\\w.-]{1,24}+){1,40}+/?");

  /** A relative path of short names, with an extension in lower case. */
  private static final Pattern RELATIVE_PATH =
      Pattern.compile(
          "(?=\\S{1,1000}\\.[a-z][a-z0-9]{1,9}$)[\\w-]{1,24}+(?:/[\\w.-]{1,24}+){1,40}+");

  /** A date with or without its time. */
  private static final Pattern DATE =
      Pattern.compile("\\d{4}-\\d\\d-\\d\\d(?:T[\\d:.]{4,18}+[Z+-]?[\\d:]{0,6}+)?");

  /** A number with its unit of time. */
  private static final Pattern DURATION =
      Pattern.compile("\\d{1,10}+(?:ms|[smhdw]|(?:second|minute|hour|day|week|month|year)s?)");

  /** The name of an HTTP header of its own, {@code X-API-Key}. */
  private static final Pattern HEADER_NAME = Pattern.compile("X(?:-[A-Z][A-Za-z]{0,20}+){1,6}+");

  /** One word, no longer than words are, or a few of them in camel case. */
  private static final Pattern WORDS =
      Pattern.compile("[A-Z]?[a-z]{1,15}+(?:[A-Z][a-z]{2,15}+){0,5}+");

  /** One word in upper case. */
  private static final Pattern UPPER_CASE_WORD = Pattern.compile("[A-Z]{1,15}+");

  /** What a sentence, Markdown or YAML puts before a word. */
  private static final Pattern OPENING_MARKS = Pattern.compile("^[*&_`\"'(\\[{]{1,4}+");

  /** What closes a value, and is not a mark a password would end with. */
  private static final Pattern CLOSING_MARKS = Pattern.compile("[`\"')\\]},;]{1,6}+$");

  /** What a sentence or Markdown puts after a word. */
  private static final Pattern SENTENCE_MARKS = Pattern.compile("[*_`\"')\\]}.,;:!?]{1,6}+$");

  /** A value that only repeats what its key says: {@code label.password=Password}. */
  private static final Pattern CREDENTIAL_WORD_ALONE =
      Pattern.compile("(?i)[*_\"'`(\\[]{0,4}+" + CREDENTIAL_WORD + "s?[*_\"'`)\\].,;:!?]{0,6}+");

  /** A stand-in of a settings file that opens by saying so: {@code REPLACE_ME}. */
  private static final Pattern STAND_IN_PHRASE =
      Pattern.compile("(?i)(?:replace|fill|insert|enter|put|todo|tbd|my|test)[_-][a-z_-]{1,60}+");

  /** Any other stand-in, or a switch, that a settings file may give a key as plain words. */
  private static final Pattern STAND_IN_WORD =
      Pattern.compile(
          "(?i)[a-z_-]{1,60}[_-]here|changeit|replaceme|enabled|disabled|required|optional");

  /** What documentation and format strings write for the password of a URL. */
  private static final Pattern URL_PASSWORD_FIELD =
      Pattern.compile("(?i)pass|pwd?|[*.x]{1,5}+|\\{[^{}]{0,200}+}|%[a-z]|%\\(\\w{1,100}+\\)s");

  /** Which names {@link #writesOutCredential} takes for no credential, by where a value stands. */
  enum Names {
    /** None: the whole value of a settings file is the credential, a plain word included. */
    HIDDEN,
    /** A name as it stands: in data, {@code Welcome!} is a value and not the end of a sentence. */
    SHOWN,
    /** A name with the marks a sentence or Markdown puts around it, too. */
    SHOWN_IN_PROSE
  }

  private static final Pattern NAME_SEPARATOR = Pattern.compile("[-_./:]");

  private static final Pattern NAME_PART = Pattern.compile("[a-z]{1,15}+\\d{0,4}+|\\d{1,20}+");

  /** The angle brackets a placeholder is written between, {@code <name>}. */
  private static final Pattern ANGLE_BRACKETS = Pattern.compile("[<>]");

  /** A run between angle brackets, or one the end of the text cuts off: {@code <your}. */
  private static final Pattern BRACKETED = Pattern.compile("<[^>]*+(?:>|$)");

  /** A YAML block scalar indicator: {@code |} or {@code >}, with its chomping and indentation. */
  static final String BLOCK_INDICATOR = "[|>](?:[-+][1-9]?|[1-9][-+]?)?";

  /**
   * A value that is only a block scalar indicator ({@code >-}): the value sits on the lines below
   * it, which the screen does not read, so the indicator is written out and never a stand-in
   * (#1729).
   */
  private static final Pattern BLOCK_HEADER = Pattern.compile(BLOCK_INDICATOR);

  /** A {@link #BRACKETED_NAME} in upper case: {@code GITHUB_TOKEN}. */
  private static final String UPPER_CASE_NAME = "[A-Z]{2,}+\\d{0,2}+(?:[_.-][A-Z]{2,}+\\d{0,2}+)*+";

  /** A {@link #BRACKETED_NAME} in lower case: {@code your-token}. */
  private static final String LOWER_CASE_NAME = "[a-z]{2,}+\\d{0,2}+(?:[_.-][a-z]{2,}+\\d{0,2}+)*+";

  /** A {@link #BRACKETED_NAME} capitalised and run together: {@code GitHubToken}. */
  private static final String CAMEL_CASE_NAME =
      "(?:[A-Z][a-z]++|[a-z]{2,}+)(?:[A-Z][a-z]++)*+\\d{0,2}+";

  /**
   * A placeholder written as a name between angle brackets ({@code <GITHUB_TOKEN>}, {@code
   * <your-token>}, {@code <GitHubToken>}): words of two letters or more, each with at most two
   * digits after it, in one case and joined by {@code _}, {@code -} or {@code .}, or capitalised
   * and run together. A run of letters and digits cased at random is no name.
   */
  private static final Pattern BRACKETED_NAME =
      Pattern.compile(
          "<(?:" + UPPER_CASE_NAME + "|" + LOWER_CASE_NAME + "|" + CAMEL_CASE_NAME + ")>");

  /** What parts the words of a value: anything but a letter or a digit. */
  private static final Pattern NON_ALPHANUMERIC = Pattern.compile("[^A-Za-z0-9]++");

  /** A lower-case word with at most four digits after it, or a number. */
  private static final Pattern LOWER_WORD = Pattern.compile("[a-z]++\\d{0,4}+|\\d++");

  /**
   * A shell reference with a default ({@code ${VAR:-default}}, {@code ${VAR-default}}, {@code
   * ${VAR:=default}}, {@code ${VAR=default}}); group 1 is the default, which is written out.
   */
  private static final Pattern SHELL_DEFAULT =
      Pattern.compile("\\$\\{[A-Za-z_]\\w{0,100}+:?[-=]([^}]{0,200}+)}");

  /**
   * Case-insensitive fragments that mark a value as a placeholder rather than a credential. Each is
   * a word no provider's random alphabet produces by chance at a rate that matters.
   */
  private static final List<String> PLACEHOLDER_FRAGMENTS =
      List.of(
          "example",
          "sample",
          "dummy",
          "placeholder",
          "changeme",
          "change_me",
          "change-me",
          "redacted",
          "your_",
          "your-",
          "yourkey",
          "yourtoken",
          "fake",
          "xxxx",
          "****",
          "<",
          ">",
          "${",
          "{{",
          "$(",
          "%s",
          "...",
          "…");

  /** A run of one character this long is filler ({@code AAAAAAAA}, {@code 00000000}). */
  private static final Pattern REPEATED_RUN = Pattern.compile("(.)\\1{5,}");

  /**
   * A value made of identifier words — {@code spring.datasource.password}, {@code DB_PASSWORD},
   * {@code my-app-secret-v2} — names a credential rather than being one.
   */
  private static final Pattern IDENTIFIER_WORD = Pattern.compile("[a-z]+\\d{0,2}|[A-Z]+\\d{0,2}");

  private static final Pattern IDENTIFIER_SEPARATOR = Pattern.compile("[._/-]");

  /**
   * A construct only a regular expression writes (#981): a group or lookaround opener {@code (?}, a
   * character class holding a range ({@code [A-Za-z0-9_-]}), or a class escape ({@code \d}, {@code
   * \w}, {@code \s}, {@code \b}). Bounded, so a long value costs one linear pass.
   */
  private static final Pattern REGEX_CONSTRUCT =
      Pattern.compile("\\(\\?|\\[[^\\]]{0,64}?[A-Za-z0-9]-[A-Za-z0-9]|\\\\[dDwWsSbB]");

  /** The characters that carry a regular expression's structure. */
  private static final String REGEX_STRUCTURE = "()[]{}\\|?*+^$";

  /**
   * The start of a PEM body: base64 of at least a line's worth, either on the line after the header
   * or after a literal {@code \n} on the header's own line (a key pasted into a JSON or YAML
   * string), or the {@code Proc-Type} header of a legacy encrypted key. A header with no body
   * behind it is code that parses or builds keys, not a key.
   */
  private static final Pattern PEM_BODY =
      Pattern.compile("^\\s*[\"']?(?:[A-Za-z0-9+/=]{40,}|Proc-Type:)");

  private static final Pattern PEM_BODY_ON_HEADER_LINE =
      Pattern.compile("-----(?:\\\\n|\\\\r\\\\n)[A-Za-z0-9+/=]{40,}");

  /**
   * Lines {@link #assignments} parsed, for tests that pin one parse a line. Counted, never read.
   */
  static final AtomicLong ASSIGNMENT_PARSES = new AtomicLong();

  private SecretScanner() {}

  /**
   * Every secret on one added line; {@code nextLine} is the new-side line after it (or {@code
   * null}), read only to tell a private key from code that names the PEM header. A value one of the
   * known-format rules claimed is not reported again by the generic assignment rule, so a {@code
   * token = "ghp_..."} line raises one finding, graded by the specific rule.
   */
  static List<Hit> scan(String line, String nextLine, double entropyThreshold) {
    var hits = new ArrayList<Hit>();
    for (var format : KNOWN_FORMATS.entrySet()) {
      Matcher matcher = format.getValue().matcher(line);
      while (matcher.find()) {
        var literal = matcher.group(1);
        var rule = format.getKey();
        boolean reported =
            rule == SecurityRule.PRIVATE_KEY ? hasPemBody(line, nextLine) : !isPlaceholder(literal);
        if (reported) {
          hits.add(new Hit(rule, literal, null));
        }
      }
    }
    if (line.length() > MAX_GENERIC_LINE_LENGTH) {
      return hits;
    }
    var enclosing = enclosingLiterals(line);
    Matcher generic = GENERIC_ASSIGNMENT.matcher(line);
    while (generic.find()) {
      var value = generic.group(3);
      if (claimed(hits, value)
          || insideStringLiteral(line, generic, enclosing)
          || !looksLikeSecret(value, entropyThreshold)) {
        continue;
      }
      hits.add(new Hit(SecurityRule.GENERIC_SECRET, value, generic.group(1)));
    }
    return hits;
  }

  /** A complete quoted string's location; its contents never leave the scanner. */
  private record StringLiteral(int start, int end) {}

  /**
   * The enclosing quoted string at each character, read once on a generic-rule line (#981). Other
   * quote characters inside a string are ordinary contents, and an escaped quote does not close it.
   * Incomplete strings are left unclassified, so uncertain text still gets scanned.
   */
  private static StringLiteral[] enclosingLiterals(String line) {
    var enclosing = new StringLiteral[line.length()];
    int at = 0;
    while (at < line.length()) {
      char quote = line.charAt(at);
      if ("\"'`".indexOf(quote) < 0) {
        at++;
      } else {
        int end = at + 1;
        while (end < line.length() && line.charAt(end) != quote) {
          end += line.charAt(end) == '\\' ? 2 : 1;
        }
        if (end >= line.length()) {
          return enclosing;
        }
        var literal = new StringLiteral(at, end);
        Arrays.fill(enclosing, at + 1, end, literal);
        at = end + 1;
      }
    }
    return enclosing;
  }

  /**
   * Whether a generic assignment sits inside sample text, including a before/text-before/prefix
   * sample or a string assigned to a fixture/sample/example-named variable (#981). New sample forms
   * must end after the credential assignment, with whitespace only before the outer close, and sit
   * on a standalone sample line: no unknown outer call, expression or extra statement. Unknown
   * prefixes and command suffixes stay scanned, even with a sample-named target. The enclosing
   * string must contain both key and value; a quoted JSON/dictionary key ends before its value and
   * remains a real assignment. A command argument after a word (sh -c 'API_KEY="…"') stays scanned.
   * A command supplied as a bare-key quoted list element is still indistinguishable from sample
   * text to this lexical guard; known-format matches remain independent.
   */
  private static boolean insideStringLiteral(
      String line, Matcher generic, StringLiteral[] enclosing) {
    var literal = enclosing[generic.start(1)];
    return literal != null
        && generic.end(3) < literal.end()
        && inSamplePosition(
            line, literal.start(), generic.start(1), generic.end(), literal.end(), enclosing);
  }

  /** Explicit sample prose, read only within the bounded generic-rule line. */
  private static final Pattern SAMPLE_PROSE_PREFIX =
      Pattern.compile("(?i)\\s*(?:before|text\\s+before|prefix)\\s*");

  /** A recognized sample position and complete assignment, retaining old bare-key list inputs. */
  private static boolean inSamplePosition(
      String line, int quote, int key, int assignmentEnd, int quoteEnd, StringLiteral[] enclosing) {
    int at = quote - 1;
    while (at >= 0 && Character.isWhitespace(line.charAt(at))) {
      at--;
    }
    boolean bareKey = key == quote + 1;
    if (!bareKey && !SAMPLE_PROSE_PREFIX.matcher(line).region(quote + 1, key).matches()) {
      // New enclosing-string forms must read like samples. A command container with an
      // arbitrary prefix is still scanned, regardless of how its collection is constructed.
      return false;
    }
    boolean complete = completeSample(line, assignmentEnd, quoteEnd, enclosing);
    if (at >= 0 && "=:".indexOf(line.charAt(at)) >= 0) {
      return sampleAssignment(line, at) && standalonePrefix(line, at + 1) && complete;
    }
    if (at < 0 || "[{".indexOf(line.charAt(at)) >= 0) {
      return bareKey || rawSample(line, at, complete);
    }
    char before = line.charAt(at);
    if (before == '(' || before == ',') {
      return bareKey || (sampleContainer(line, at) && complete);
    }
    return false;
  }

  private static boolean whitespaceOnly(String line, int start, int end) {
    for (int at = start; at < end; at++) {
      if (!Character.isWhitespace(line.charAt(at))) {
        return false;
      }
    }
    return true;
  }

  /** Whether the assignment target has an explicit fixture/sample/example name. */
  private static boolean sampleAssignment(String line, int operator) {
    int end = operator;
    while (end > 0
        && (Character.isWhitespace(line.charAt(end - 1))
            || ":=\"'".indexOf(line.charAt(end - 1)) >= 0)) {
      end--;
    }
    int start = end;
    while (start > 0 && Character.isJavaIdentifierPart(line.charAt(start - 1))) {
      start--;
    }
    var name = line.substring(start, end).toLowerCase(Locale.ROOT);
    return name.contains("fixture") || name.contains("sample") || name.contains("example");
  }

  private static final List<String> SAMPLE_BUILDERS =
      List.of(
          "List.of",
          "java.util.List.of",
          "Set.of",
          "java.util.Set.of",
          "Arrays.asList",
          "java.util.Arrays.asList",
          "Stream.of",
          "java.util.stream.Stream.of");

  /** New sample forms must be a standalone literal/factory or a simple sample-named assignment. */
  private static boolean sampleContainer(String line, int beforeQuote) {
    int opening = line.lastIndexOf('(', beforeQuote);
    int array = Math.max(line.lastIndexOf('[', beforeQuote), line.lastIndexOf('{', beforeQuote));
    if (array > opening) {
      return standalonePrefix(line, array);
    }
    if (opening < 0) {
      return false;
    }
    var call = line.substring(0, opening).stripTrailing();
    return SAMPLE_BUILDERS.stream()
        .anyMatch(
            builder ->
                call.endsWith(builder) && standalonePrefix(line, call.length() - builder.length()));
  }

  private static boolean rawSample(String line, int opening, boolean complete) {
    return complete && standalonePrefix(line, Math.max(0, opening));
  }

  /** No outer calls, preceding statement, operator expression or unknown assignment target. */
  private static boolean standalonePrefix(String line, int end) {
    while (end > 0 && Character.isWhitespace(line.charAt(end - 1))) {
      end--;
    }
    if (end == 0) {
      return true;
    }
    int operator = end - 1;
    if ("=:".indexOf(line.charAt(operator)) < 0 || !sampleAssignment(line, operator)) {
      return false;
    }
    int angle = 0;
    for (int at = 0; at < operator; at++) {
      char c = line.charAt(at);
      if (!Character.isJavaIdentifierPart(c)
          && !Character.isWhitespace(c)
          && ".<>[],:'\"".indexOf(c) < 0) {
        return false;
      }
      angle = sampleTypeDepth(c, angle);
      if (angle < 0) {
        return false;
      }
    }
    return angle == 0;
  }

  /** Commas may belong to a balanced generic type, but cannot precede a sibling entry. */
  private static int sampleTypeDepth(char c, int depth) {
    if (c == '<') {
      return depth + 1;
    }
    if (c == '>') {
      return depth == 0 ? -1 : depth - 1;
    }
    return c == ',' && depth == 0 ? -1 : depth;
  }

  private static boolean completeSample(
      String line, int assignmentEnd, int quoteEnd, StringLiteral[] enclosing) {
    return whitespaceOnly(line, assignmentEnd, quoteEnd)
        && simpleSampleTail(line, quoteEnd, enclosing);
  }

  /** Only collection closings, further quoted inputs, or a final terminator/comment follow. */
  private static boolean simpleSampleTail(String line, int quoteEnd, StringLiteral[] enclosing) {
    int at = quoteEnd + 1;
    boolean afterComma = false;
    while (at < line.length()) {
      char c = line.charAt(at);
      int next = sampleTailTokenEnd(line, at, afterComma, enclosing);
      if (next <= at) {
        return false;
      }
      if (c == ',') {
        afterComma = true;
      } else if ("\"'`".indexOf(c) >= 0) {
        afterComma = false;
      }
      at = next;
    }
    return true;
  }

  private static int sampleTailTokenEnd(
      String line, int at, boolean afterComma, StringLiteral[] enclosing) {
    char c = line.charAt(at);
    if (Character.isWhitespace(c) || ")]},".indexOf(c) >= 0) {
      return at + 1;
    }
    if (c == ';') {
      return onlyCommentTail(line, at + 1) ? line.length() : -1;
    }
    if (line.startsWith("//", at) || line.startsWith("#", at)) {
      return line.length();
    }
    return afterComma ? completeLiteralEnd(line, at, enclosing) + 1 : -1;
  }

  private static boolean onlyCommentTail(String line, int at) {
    while (at < line.length() && Character.isWhitespace(line.charAt(at))) {
      at++;
    }
    return at == line.length() || line.startsWith("//", at) || line.startsWith("#", at);
  }

  private static int completeLiteralEnd(String line, int at, StringLiteral[] enclosing) {
    if ("\"'`".indexOf(line.charAt(at)) < 0 || at + 1 == line.length()) {
      return -1;
    }
    if (line.charAt(at + 1) == line.charAt(at)) {
      return at + 1;
    }
    var literal = enclosing[at + 1];
    return literal != null ? literal.end() : -1;
  }

  /** Whether a private-key header is followed by a key body; see {@link #PEM_BODY}. */
  private static boolean hasPemBody(String headerLine, String nextLine) {
    return PEM_BODY_ON_HEADER_LINE.matcher(headerLine).find()
        || (nextLine != null && PEM_BODY.matcher(nextLine).find());
  }

  /** Whether a line reads as part of a PEM key body, for scrubbing the body out of other text. */
  static boolean isPemBodyLine(String line) {
    return PEM_BODY.matcher(line).find();
  }

  private static boolean claimed(List<Hit> hits, String value) {
    for (Hit hit : hits) {
      if (value.contains(hit.literal())) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether {@code line} writes out a value that {@linkplain #looksLikeSecret reads as a
   * credential} at {@code bar}, under any key or none (#1631), whatever marks it holds: what the
   * assignment rule reads and what it does not, such as a value parted from its key by a blank, a
   * password in a URL's user part, or a quoted string inside a {@code ${{ … }}} expression. Each
   * value is read whole and in pieces ({@link #writesOut}). A reference counts for what it writes
   * out itself ({@link #REFERENCE}): the quoted strings of an expression or a template, a shell
   * fallback, a command. A bare reference writes out nothing.
   */
  static boolean holdsWrittenOutValue(String line, double bar) {
    var text = new StringBuilder();
    Matcher reference = REFERENCE.matcher(line);
    int at = 0;
    while (reference.find()) {
      text.append(line, at, reference.start()).append(' ');
      at = reference.end();
      var quoting = reference.group("quoting");
      if (quoting != null) {
        Matcher quoted = QUOTED_STRING.matcher(quoting);
        while (quoted.find()) {
          text.append(Objects.requireNonNullElse(quoted.group(1), quoted.group(2))).append(' ');
        }
      }
      text.append(Objects.toString(reference.group("fallback"), ""))
          .append(' ')
          .append(Objects.toString(reference.group("command"), ""))
          .append(' ');
    }
    text.append(line, at, line.length());
    boolean afterKey = false;
    for (var run : VALUE_BOUNDS.split(text)) {
      boolean key = KEY_END.matcher(run).find();
      if (writesOut(run, afterKey && !key ? VARIABLE_PREFIX : KEY_PREFIX, bar)) {
        return true;
      }
      afterKey = key;
    }
    return false;
  }

  /**
   * Whether {@code run}, a run of a line between blanks and quotes, writes out a credential: read
   * whole, after the key {@code keyPrefix} finds it opening with, or in any of the pieces its marks
   * cut it into ({@link #VALUE_DELIMITERS}). A run that follows a key ({@code DB_PASS: …}, {@code
   * KEY="…"}) is that key's value, so only a variable a command line sets is read off it; any other
   * run is read after the {@code KEY=} or {@code KEY:} it opens with. An ARN is read as it stands.
   */
  private static boolean writesOut(String run, Pattern keyPrefix, double bar) {
    var key = keyPrefix.matcher(run);
    var whole = key.lookingAt() && !ARN.matcher(run).lookingAt() ? run.substring(key.end()) : run;
    return readsAsCredential(whole, bar)
        || Arrays.stream(VALUE_DELIMITERS.split(run))
            .anyMatch(piece -> !piece.isEmpty() && looksLikeSecret(piece, bar));
  }

  /**
   * Whether {@code value} is one or more names between angle brackets with only marks around and
   * between them ({@code <GITHUB_TOKEN>}, {@code <DOCKER_USER>:<DOCKER_PASSWORD>}): a placeholder.
   */
  private static boolean isBracketedNames(String value) {
    var names = BRACKETED_NAME.matcher(value);
    return names.find() && names.replaceAll("").chars().noneMatch(Character::isLetterOrDigit);
  }

  /**
   * Whether {@code value}, read whole, {@linkplain #looksLikeSecret reads as a credential} and
   * names no place: not an ARN, and not made only of lower-case words and numbers, as an image
   * reference or a host and port are, whose marks alone can lift them past the entropy bar. A value
   * made of names between angle brackets and marks alone ({@link #isBracketedNames}) is a
   * placeholder, as the scan reads it (#926); in any other value the angle brackets are read as the
   * plain marks they are, as a {@code #} would be, since a credential may hold them, around a word
   * or as its only marks.
   */
  private static boolean readsAsCredential(String value, double bar) {
    var text = ANGLE_BRACKETS.matcher(value).replaceAll("#");
    return !text.isEmpty()
        && !isBracketedNames(value)
        && !ARN.matcher(text).lookingAt()
        && !Arrays.stream(NON_ALPHANUMERIC.split(text))
            .allMatch(word -> word.isEmpty() || LOWER_WORD.matcher(word).matches())
        && looksLikeSecret(text, bar);
  }

  /**
   * Whether a generic assignment's literal reads as a credential: not a placeholder, not an
   * identifier, not a URL or path, at least one non-letter character and two character classes, and
   * a Shannon entropy at or above the threshold.
   */
  static boolean looksLikeSecret(String value, double entropyThreshold) {
    if (isPlaceholder(value)
        || isInterpolation(value)
        || value.startsWith("$")
        || value.startsWith("/")
        || value.startsWith("./")
        || value.startsWith("~/")
        || value.contains("://")
        || isIdentifier(value)
        || isRegex(value)) {
      return false;
    }
    return characterClasses(value) >= 2
        && value.chars().anyMatch(c -> !Character.isLetter(c))
        && entropy(value) >= entropyThreshold;
  }

  /**
   * Whether {@code value}, assigned to a credential-named key in a configuration file, is written
   * out there (#1958). It differs from {@link #looksLikeSecret} where a random password does from a
   * token: one may open with {@code $} or {@code /}, hold angle brackets, or use one kind of
   * character only. A stand-in, a URL, a path, a header name, a time and the credential word itself
   * are none, nor is a name where {@code names} shows it.
   */
  static boolean writesOutCredential(String value, double bar, Names names) {
    return !isStandIn(value)
        && !value.contains("://")
        && !isPath(value)
        && !HEADER_NAME.matcher(value).matches()
        && !isTime(value)
        && !CREDENTIAL_WORD_ALONE.matcher(value).matches()
        && !ARN.matcher(value).lookingAt()
        && !(names == Names.HIDDEN
            ? isSettingStandIn(value)
            : isIdentifier(value) || isName(value, names))
        && entropy(value) >= bar;
  }

  /**
   * Whether {@code value}, the password in the user part of a URL, stands for one: a {@linkplain
   * #isStandIn stand-in}, the field of a format string, or a word such as {@code password}. Any
   * other word is a password, {@code postgres} included.
   */
  static boolean isUrlPasswordStandIn(String value) {
    return isStandIn(value)
        || isSettingStandIn(value)
        || CREDENTIAL_WORD_ALONE.matcher(value).matches()
        || URL_PASSWORD_FIELD.matcher(value).matches();
  }

  private static boolean isPath(String value) {
    return ABSOLUTE_PATH.matcher(value).matches() || RELATIVE_PATH.matcher(value).matches();
  }

  private static boolean isTime(String value) {
    return DATE.matcher(value).matches() || DURATION.matcher(value).matches();
  }

  private static boolean isSettingStandIn(String value) {
    return STAND_IN_PHRASE.matcher(value).matches() || STAND_IN_WORD.matcher(value).matches();
  }

  /**
   * Whether {@code value} is one word, or lower-case words and numbers joined as a resource name
   * joins them ({@code my-app-credentials-v2}), with or without the marks {@code names} allows
   * around it. A run of letters longer than a word is none, nor is a value with any other mark in
   * it: a password may well be lower-case.
   */
  private static boolean isName(String value, Names names) {
    var after = names == Names.SHOWN ? CLOSING_MARKS : SENTENCE_MARKS;
    var text = after.matcher(OPENING_MARKS.matcher(value).replaceFirst("")).replaceFirst("");
    if (text.isEmpty()
        || WORDS.matcher(text).matches()
        || UPPER_CASE_WORD.matcher(text).matches()) {
      return true;
    }
    var words = NAME_SEPARATOR.split(text, -1);
    return words.length >= 2
        && Arrays.stream(words).allMatch(word -> NAME_PART.matcher(word).matches());
  }

  /**
   * Whether the value is two or more identifier words joined by separators. Split rather than one
   * repeated group, which would backtrack through every separator of a long value.
   */
  private static boolean isIdentifier(String value) {
    var words = IDENTIFIER_SEPARATOR.split(value, -1);
    return words.length >= 2
        && Arrays.stream(words).allMatch(word -> IDENTIFIER_WORD.matcher(word).matches());
  }

  /** Whether the whole value is a reference to the environment or a template; see INTERPOLATION. */
  static boolean isInterpolation(String value) {
    return INTERPOLATION.matcher(value).matches() || VARIABLE_REFERENCE.matcher(value).matches();
  }

  /**
   * Whether a value stands in for a credential rather than writing one out: an {@link
   * #isInterpolation interpolation} or a {@link #isPlaceholder placeholder}, angle brackets marking
   * one only when no letter or digit stands outside them ({@link #isBracketedPlaceholder}), any
   * other value holding them read as it would be with a {@code #} for each (#1631). A shell default
   * ({@code ${API_TOKEN:-…}}) is written out, so it counts only when the default is empty or itself
   * a stand-in: {@code ${API_TOKEN:-changeme}} is one, and a default that writes a credential out
   * is a committed credential. A block scalar indicator ({@code >-}) is never one: its value is the
   * lines below it, which the screen does not read (#1729).
   */
  static boolean isStandIn(String value) {
    if (BLOCK_HEADER.matcher(value).matches()) {
      return false;
    }
    Matcher shellDefault = SHELL_DEFAULT.matcher(value);
    if (shellDefault.matches()) {
      var fallback = shellDefault.group(1);
      return fallback.isEmpty() || isStandIn(fallback);
    }
    return isInterpolation(value)
        || isBracketedPlaceholder(value)
        || isPlaceholder(ANGLE_BRACKETS.matcher(value).replaceAll("#"));
  }

  /**
   * Whether {@code value} holds angle brackets with no letter or digit outside them: {@code
   * <GITHUB_TOKEN>}, {@code <DOCKER_USER>:<DOCKER_PASSWORD>}, and {@code <your}, the start of
   * {@code <your token here>} that an assignment's value stops at, a {@code <} the value's end cuts
   * off running to that end. A placeholder written between them, as the scan reads it (#926).
   */
  private static boolean isBracketedPlaceholder(String value) {
    return ANGLE_BRACKETS.matcher(value).find()
        && BRACKETED.matcher(value).replaceAll("").chars().noneMatch(Character::isLetterOrDigit);
  }

  /** The GitHub expression context a value reads a variable from ({@link #CONTEXT_REFERENCE}). */
  enum Context {
    /** A secret the repository or the organization holds: no file declares its value. */
    SECRETS,
    /** A variable the repository or the organization holds: no file declares its value. */
    VARS,
    /** An environment variable the workflow, a job or a step declares in an {@code env:} block. */
    ENV
  }

  /**
   * One assignment a line makes, to any key ({@link #assignments}).
   *
   * @param key the key, lower-cased
   * @param copied the variable the value copies, lower-cased, when the value is a stand-in that
   *     opens with a reference to one: a shell reference ({@link #COPIED_VARIABLE}), or a {@code
   *     secrets} or {@code env} expression; a {@code vars} expression copies nothing the file
   *     holds. Otherwise {@code null}
   * @param writtenOut whether the value is written out rather than a {@link #isStandIn stand-in}
   * @param context the GitHub expression context the value reads its variable from, or {@code null}
   *     for any other value
   * @param references every variable the value names in those forms, anywhere in it and whatever
   *     else it holds, lower-cased, each once ({@link SecretScanner#references}): {@code npm_token}
   *     for {@code "Bearer $NPM_TOKEN"}; {@code copied} is among them when there is one
   * @param unfollowed whether the value, a stand-in, reads a source the screen does not follow
   *     ({@link SecretScanner#readsUnfollowedSource}): what it gives, a committed default or a
   *     generated value, no line the screen reads shows
   */
  record Assignment(
      String key,
      String copied,
      boolean writtenOut,
      Context context,
      List<String> references,
      boolean unfollowed) {

    /** Whether the key names a credential. */
    boolean credential() {
      return namesCredential(key);
    }
  }

  /**
   * Every assignment {@code line} makes, in line order (#926, #1631): {@code ENV
   * VET_BOARD_API_TOKEN=${API_TOKEN}} assigns {@code vet_board_api_token} a stand-in that copies
   * {@code api_token}. None for a line longer than {@link #MAX_GENERIC_LINE_LENGTH}.
   */
  static List<Assignment> assignments(String line) {
    ASSIGNMENT_PARSES.incrementAndGet();
    var assignments = new ArrayList<Assignment>();
    if (line.length() > MAX_GENERIC_LINE_LENGTH) {
      return assignments;
    }
    Matcher assigned = ASSIGNED_VALUE.matcher(line);
    while (assigned.find()) {
      assignments.add(assignment(line, assigned.group(1), assigned.group(3), assigned.start(3)));
    }
    return assignments;
  }

  /**
   * The assignments of {@code line} that {@link #assignments} does not read, each of which writes a
   * value out with a blank in it (#1631): a quoted value holding blanks, and, in a Dockerfile, an
   * {@code ENV} instruction that parts its key from its value with one. They are read only to keep
   * a finding: what they assign is never taken for a key a stand-in finding names.
   */
  static List<Assignment> spacedAssignments(String line, boolean dockerfile) {
    var spaced = new ArrayList<Assignment>();
    if (line.length() > MAX_GENERIC_LINE_LENGTH) {
      return spaced;
    }
    if (line.indexOf('"') >= 0 || line.indexOf('\'') >= 0) {
      Matcher quoted = QUOTED_WITH_BLANKS.matcher(line);
      while (quoted.find()) {
        spaced.add(assignment(line, quoted.group(1), quoted.group(3), quoted.start(3)));
      }
    }
    Matcher env = ENV_SPACE_FORM.matcher(line);
    if (dockerfile && env.matches()) {
      spaced.add(assignment(line, env.group(1), env.group(2).strip(), env.start(2)));
    }
    return spaced;
  }

  /** {@code key} assigned {@code value}, which starts at {@code valueStart} on {@code line}. */
  private static Assignment assignment(String line, String key, String value, int valueStart) {
    var lowerKey = key.toLowerCase(Locale.ROOT);
    var references = references(line, value, valueStart);
    if (!isStandIn(value)) {
      return new Assignment(lowerKey, null, true, null, references, false);
    }
    boolean unfollowed = readsUnfollowedSource(line, valueStart);
    var expression = CONTEXT_REFERENCE.matcher(line).region(valueStart, line.length());
    if (expression.lookingAt()) {
      var context = Context.valueOf(expression.group(1).toUpperCase(Locale.ROOT));
      var variable = expression.group(2).toLowerCase(Locale.ROOT);
      return new Assignment(
          lowerKey,
          context == Context.VARS ? null : variable,
          false,
          context,
          references,
          unfollowed);
    }
    return new Assignment(
        lowerKey, copiedVariable(line, valueStart), false, null, references, unfollowed);
  }

  /**
   * Whether the value starting at {@code valueStart} on {@code line} reads a source the screen does
   * not follow (#1631): a command, {@code $(…)} or one between backticks, or a {@code {{ … }}}
   * expression or template other than a lone {@code secrets}, {@code vars} or {@code env}
   * expression ({@link #CONTEXT_REFERENCE}). The value is read whole on the line, up to its closing
   * quote or, unquoted, to a comment or the line's end, since an assignment's value stops at the
   * first blank: {@code ${{ secrets.A }}-${{ inputs.b }}} reads an input. A {@code ${{
   * inputs.api_token }}} whose default writes a credential out stands in as well as a secret's
   * does, and only a line the screen does not read shows which it is.
   */
  private static boolean readsUnfollowedSource(String line, int valueStart) {
    var whole = line.substring(valueStart, valueEnd(line, valueStart));
    // A value follows its key, so a character stands before it: the quote that opens it, if any.
    char opening = line.charAt(valueStart - 1);
    if (opening == '`' || whole.contains("$(") || whole.indexOf('`') >= 0) {
      return true;
    }
    var expression = CONTEXT_REFERENCE.matcher(line);
    for (int at = whole.indexOf("{{"); at >= 0; at = whole.indexOf("{{", at + 2)) {
      if (at == 0
          || whole.charAt(at - 1) != '$'
          || !expression.region(valueStart + at - 1, line.length()).lookingAt()) {
        return true;
      }
    }
    return false;
  }

  /**
   * Where the value starting at {@code valueStart} on {@code line} ends: at its closing quote;
   * unquoted after a YAML key's colon, at a comment or the line's end, since a plain scalar holds
   * blanks; otherwise at the first blank outside a {@code ${{ … }}} expression, which is read
   * whole. The line's end when nothing closes it.
   */
  private static int valueEnd(String line, int valueStart) {
    char opening = line.charAt(valueStart - 1);
    int end;
    if (opening == '"' || opening == '\'' || opening == '`') {
      end = line.indexOf(opening, valueStart);
    } else if (line.substring(0, valueStart).stripTrailing().endsWith(":")) {
      end = line.indexOf(" #", valueStart);
    } else {
      end = unquotedEnd(line, valueStart);
    }
    return end < 0 ? line.length() : end;
  }

  /** Where an unquoted value after {@code =} ends: at a blank outside a {@code ${{ … }}}. */
  private static int unquotedEnd(String line, int valueStart) {
    int end = valueStart;
    while (end < line.length() && !Character.isWhitespace(line.charAt(end))) {
      int closes = line.startsWith("${{", end) ? line.indexOf("}}", end) : -1;
      end = closes < 0 ? end + 1 : closes + 2;
    }
    return end;
  }

  /**
   * The variables {@code value}, which starts at {@code valueStart} on {@code line}, names anywhere
   * in it, lower-cased, each once (#1631): through a shell reference ({@link #NAMED_VARIABLE}), in
   * the order they stand, then through a {@code secrets} or {@code env} expression, read from the
   * line, since an expression holds blanks a value stops at. What the rest of the value reads as
   * does not matter: {@code Bearer $NPM_TOKEN} names {@code npm_token}, as {@code $NPM_TOKEN} does.
   * A {@code vars} expression names nothing the file holds.
   */
  private static List<String> references(String line, String value, int valueStart) {
    var names = new LinkedHashSet<String>();
    var named = NAMED_VARIABLE.matcher(value);
    while (named.find()) {
      var name = Objects.requireNonNullElse(named.group(1), named.group(2));
      names.add(name.toLowerCase(Locale.ROOT));
    }
    var expression = CONTEXT_REFERENCE.matcher(line);
    for (int at = value.indexOf("${{"); at >= 0; at = value.indexOf("${{", at + 1)) {
      expression.region(valueStart + at, line.length());
      if (expression.lookingAt() && !"vars".equals(expression.group(1))) {
        names.add(expression.group(2).toLowerCase(Locale.ROOT));
      }
    }
    return List.copyOf(names);
  }

  /**
   * The variable a stand-in value starting at {@code valueStart} copies through a shell reference,
   * lower-cased, or {@code null} when it opens with none: a placeholder, a command or a template.
   * The value is read from the line itself, as the expression check before it reads it, since an
   * expression holds spaces the assignment's value stops at.
   */
  private static String copiedVariable(String line, int valueStart) {
    for (var reference : COPIED_VARIABLE) {
      var copy = reference.matcher(line).region(valueStart, line.length());
      if (copy.lookingAt()) {
        return copy.group(1).toLowerCase(Locale.ROOT);
      }
    }
    return null;
  }

  /**
   * The credential-named keys {@code line} assigns, lower-cased, in line order: {@code
   * booking_api_token} for {@code ENV BOOKING_API_TOKEN=${BOOKING_API_TOKEN}}.
   */
  static List<String> assignedCredentialKeys(String line) {
    return credentialKeys(assignments(line));
  }

  /** The credential-named keys of {@code assignments}, a line's, in line order. */
  static List<String> credentialKeys(List<Assignment> assignments) {
    return assignments.stream().filter(Assignment::credential).map(Assignment::key).toList();
  }

  /** Whether a key or identifier names a credential, by the generic rule's credential words. */
  static boolean namesCredential(String key) {
    return CREDENTIAL_KEY.matcher(key).find();
  }

  /**
   * Whether every credential-named key the line assigns gets a {@link #isStandIn stand-in}, with a
   * shell default only when the default is one too, at least one key is assigned, and no rule of
   * {@link #scan} matches the line (#926). Such a line names where a credential comes from, or
   * stands in for one in documentation: {@code ENV API_TOKEN=${API_TOKEN}}, {@code
   * FLEET_API_TOKEN=changeme}.
   */
  static boolean assignsOnlyStandIns(String line, double entropyThreshold) {
    return assignsOnlyStandIns(line, assignments(line), entropyThreshold);
  }

  /** {@link #assignsOnlyStandIns(String, double)} over {@code assignments}, the line's, parsed. */
  static boolean assignsOnlyStandIns(
      String line, List<Assignment> assignments, double entropyThreshold) {
    var credentials = assignments.stream().filter(Assignment::credential).toList();
    return !credentials.isEmpty()
        && credentials.stream().noneMatch(Assignment::writtenOut)
        && scan(line, null, entropyThreshold).isEmpty();
  }

  /**
   * Whether the value is a regular expression rather than a credential (#981), such as {@code
   * TOKEN_END = "(?![A-Za-z0-9_-])"}: it holds a {@link #REGEX_CONSTRUCT} and at least a quarter of
   * its characters are {@link #REGEX_STRUCTURE}. A password with the odd bracket or question mark
   * has neither a construct nor that density.
   */
  private static boolean isRegex(String value) {
    if (!REGEX_CONSTRUCT.matcher(value).find()) {
      return false;
    }
    long structure = value.chars().filter(c -> REGEX_STRUCTURE.indexOf(c) >= 0).count();
    return structure * 4 >= value.length();
  }

  /** Whether a matched value is a documentation or template stand-in. */
  static boolean isPlaceholder(String value) {
    var lower = value.toLowerCase(Locale.ROOT);
    for (String fragment : PLACEHOLDER_FRAGMENTS) {
      if (lower.contains(fragment)) {
        return true;
      }
    }
    return REPEATED_RUN.matcher(value).find();
  }

  private static int characterClasses(String value) {
    return (int) value.chars().map(SecretScanner::characterClass).distinct().count();
  }

  private static int characterClass(int c) {
    if (Character.isLowerCase(c)) {
      return 0;
    }
    if (Character.isUpperCase(c)) {
      return 1;
    }
    return Character.isDigit(c) ? 2 : 3;
  }

  /** Shannon entropy of the value's characters, in bits per character. */
  static double entropy(String value) {
    if (value.isEmpty()) {
      return 0.0;
    }
    var counts = new HashMap<Integer, Integer>();
    value.chars().forEach(c -> counts.merge(c, 1, Integer::sum));
    double entropy = 0.0;
    for (var count : counts.values()) {
      double p = (double) count / value.length();
      entropy -= p * (Math.log(p) / Math.log(2));
    }
    return entropy;
  }

  /**
   * The text with every quoted literal that is assigned to a credential-named key on its line, and
   * that {@link #looksLikeSecret} at the threshold, replaced with its redacted form (#916). The
   * defence in depth for model text: the scan scrubs the values it matched, and this catches a
   * value it did not, so an assignment in a form the scan misses cannot become an echo.
   */
  static String redactAssignedLiterals(String text, double entropyThreshold) {
    return ASSIGNED_LITERAL
        .matcher(text)
        .replaceAll(
            match -> {
              var value = match.group(2);
              var whole = match.group();
              if (!looksLikeSecret(value, entropyThreshold)) {
                return Matcher.quoteReplacement(whole);
              }
              int start = match.start(2) - match.start();
              var redacted = redact(new Hit(SecurityRule.GENERIC_SECRET, value, null));
              return Matcher.quoteReplacement(
                  whole.substring(0, start)
                      + "[redacted: "
                      + redacted
                      + "]"
                      + whole.substring(start + value.length()));
            });
  }

  /**
   * The start of every literal {@link #redactAssignedLiterals} would redact in {@code line}, with
   * the literal: a credential of a diff line the scan's own rules do not read (#1958).
   */
  static Map<Integer, String> assignedLiterals(String line, double entropyThreshold) {
    var literals = new LinkedHashMap<Integer, String>();
    var assigned = ASSIGNED_LITERAL.matcher(line);
    while (assigned.find()) {
      if (looksLikeSecret(assigned.group(2), entropyThreshold)) {
        literals.put(assigned.start(2), assigned.group(2));
      }
    }
    return literals;
  }

  /** The text with every value in a {@linkplain #TOKEN_FORMATS token format} redacted (#1958). */
  static String redactTokens(String text) {
    var redacted = text;
    for (var format : TOKEN_FORMATS) {
      redacted =
          format
              .matcher(redacted)
              .replaceAll(
                  match ->
                      Matcher.quoteReplacement(
                          isPlaceholder(match.group())
                              ? match.group()
                              : CredentialRedactions.marker(
                                  redact(
                                      new Hit(SecurityRule.GITHUB_TOKEN, match.group(), null)))));
    }
    return redacted;
  }

  /**
   * The only form of a secret the bot ever shows: its first characters and its length. A
   * known-format value shows four, which is the provider prefix ({@code ghp_}, {@code AKIA}) and
   * says nothing about the credential. A generic value has no public prefix, so it shows at most
   * one character in four of its length — two of an eight-character password.
   *
   * <p>Both numbers count characters (code points), not UTF-16 units, the unit {@link
   * RedactedAnchor} matches the marker in (#1563): the shown prefix never ends on half a surrogate
   * pair, and the stated length is the one the line is found by.
   */
  static String redact(Hit hit) {
    var literal = hit.literal();
    if (hit.rule() == SecurityRule.PRIVATE_KEY) {
      return "PEM block";
    }
    int length = literal.codePointCount(0, literal.length());
    int shown =
        hit.rule() == SecurityRule.GENERIC_SECRET
            ? Math.min(REDACTED_PREFIX, length / 4)
            : REDACTED_PREFIX;
    return literal.substring(0, literal.offsetByCodePoints(0, shown)) + "…, " + length + " chars";
  }

  /**
   * {@link #redact} as it was written while it counted UTF-16 units and cut the prefix by them
   * (through v0.9.3). The two differ only for a value that holds a character of two units. Findings
   * posted then carry this form in their title, so a later round reads both to know one again.
   */
  static String redactInUnits(Hit hit) {
    var literal = hit.literal();
    if (hit.rule() == SecurityRule.PRIVATE_KEY) {
      return redact(hit);
    }
    int shown =
        hit.rule() == SecurityRule.GENERIC_SECRET
            ? Math.min(REDACTED_PREFIX, literal.length() / 4)
            : REDACTED_PREFIX;
    return literal.substring(0, shown) + "…, " + literal.length() + " chars";
  }
}
