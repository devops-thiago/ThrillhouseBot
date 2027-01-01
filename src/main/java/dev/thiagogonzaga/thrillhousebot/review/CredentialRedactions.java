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
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Collects the credentials a file's patch holds, for the text the bot writes to leave out (#1958).
 *
 * <p>It reads more than the secret scan does, because it raises no finding: a false match here
 * hides one value in the review's text. Beside what {@link SecretScanner#scan} matches, it reads a
 * value assigned to a credential-named key without quotes ({@code DB_PASSWORD=…}, {@code
 * :_authToken=…}), the {@code password} entry of a {@code .netrc} line, the password in the user
 * part of a URL, and an npm token. Removed and context lines are read too, since a finding can
 * quote those as well.
 *
 * <p>A line kept out of the scan by {@link SecurityScan#ALLOW_SECRET_MARKER} is left alone here as
 * well: someone has said that it holds no secret.
 */
final class CredentialRedactions {

  /** The longest line read for an assignment; the token formats are read on any line. */
  private static final int MAX_LINE_LENGTH = 10_000;

  /**
   * The entropy a value without quotes needs. Lower than the scan's bar, which a password of eight
   * or nine characters cannot reach however random it is.
   */
  static final double UNQUOTED_ENTROPY_BAR = 2.5;

  /**
   * A credential-named key and its operator. The credential word ends where no letter carries it
   * on, so {@code max_tokens}, {@code tokenizer} and {@code PASSENGER_ENV} are no such key. Every
   * run is bounded and possessive, and the search starts only at a credential word, so a line is
   * read in linear time.
   */
  private static final String KEY =
      "(?:(?i:"
          + SecretScanner.CREDENTIAL_WORD
          + "|secretkey|passphrase|pwd|_auth)|(?<![A-Za-z])(?i:pass))(?![a-z])(?!(?<=[A-Z])[A-Z])"
          + "[\\w.-]{0,40}+[\"']?\\s{0,4}+";

  /**
   * A {@link #KEY} with a value of one run: quoted (the groups {@code double} and {@code single})
   * or not ({@code bare}), which is also how a password that opens with a quote reads.
   */
  private static final Pattern ASSIGNMENT =
      Pattern.compile(
          KEY
              + "(?::=|=>|=|:)\\s{0,4}+"
              + "(?:\"(?<double>[^\"\\s]{8,1000}+)\"|'(?<single>[^'\\s]{8,1000}+)'"
              + "|(?<bare>\\S{8,1000}+))");

  /** A {@link #KEY} of a settings file, whose value is the rest of the line. */
  private static final Pattern SETTING = Pattern.compile(KEY + "(?<operator>[=:])\\s{0,4}+");

  /** Where a comment starts after a value. */
  private static final Pattern TRAILING_COMMENT = Pattern.compile("\\s#");

  /**
   * What may close a value without quotes in an inline map or a statement, and is not part of it.
   */
  private static final Pattern CLOSING = Pattern.compile("[,;\"'`)\\]}]{1,8}+$");

  /** The start of a call or an index expression: {@code project.property(…}, {@code data.x[0…}. */
  private static final Pattern EXPRESSION = Pattern.compile("[A-Za-z_][\\w.]{0,200}+[(\\[]");

  /** Configuration written in a language whose bare right-hand side is an expression. */
  private static final Set<String> EXPRESSION_EXTENSIONS =
      Set.of(
          "tf",
          "tfvars",
          "hcl",
          "nomad",
          "gradle",
          "sbt",
          "cue",
          "jsonnet",
          "libsonnet",
          "nix",
          "bzl",
          "bazel",
          "cmake");

  /** A bare reference to a value declared elsewhere, {@code aws_ssm_parameter.db.value}. */
  private static final Pattern REFERENCE =
      Pattern.compile("[A-Za-z_]\\w{0,99}+(?:\\.[A-Za-z_][\\w-]{0,99}+){0,10}+");

  /** What a key may name of a credential other than the credential itself. */
  private static final List<String> PROPERTIES =
      List.of(
          "header",
          "ref",
          "name",
          "file",
          "path",
          "url",
          "uri",
          "expiry",
          "expires",
          "expiration",
          "timeout",
          "ttl",
          "lifetime",
          "duration",
          "created",
          "updated",
          "length",
          "limit",
          "type",
          "encoder",
          "algorithm",
          "provider",
          "policy",
          "audience",
          "issuer",
          "scope",
          "scopes",
          "store",
          "backend",
          "claim",
          "validity",
          "seconds",
          "minutes",
          "hours",
          "days",
          "millis");

  /**
   * A key that ends by naming a property of a credential, not the credential itself: {@code
   * api_key_header}, {@code passwordSecretRef}, {@code token_expires_at}, {@code TOKEN_URL}. The
   * property is a word of its own, after a separator or as a camel-case one.
   */
  private static final Pattern PROPERTY_KEY =
      Pattern.compile(
          "(?:(?<=[_.-])(?i:"
              + String.join("|", PROPERTIES)
              + ")|(?<=[a-z0-9])(?:"
              + PROPERTIES.stream()
                  .map(word -> Character.toUpperCase(word.charAt(0)) + word.substring(1))
                  .collect(Collectors.joining("|"))
              + "))(?:[_.-]?(?i:at|in|on))?"
              + "[\"']?\\s{0,4}+(?::=|=>|=|:)\\s{0,4}+[\"'`]?$");

  /** The shortest value hidden; one below eight characters only where it stands alone. */
  private static final int SHORTEST = 6;

  private static final String DOUBLE_QUOTED = "double";
  private static final String SINGLE_QUOTED = "single";
  private static final String BARE = "bare";

  /** What may follow a value that is all its key holds. */
  private static final Pattern REST_OF_VALUE = Pattern.compile("[\\s,}\\]]{0,1000}+(?:#.*)?");

  private static final Pattern COMMENT = Pattern.compile("\\s{0,1000}+(?:[#;!]|//(?!\\S))");

  /** How far back from a value its key is read. */
  private static final int KEY_REACH = 80;

  /** The password entry of a {@code .netrc} line, which has no operator before its value. */
  private static final Pattern NETRC_PASSWORD =
      Pattern.compile("(?:^|\\s)password\\s{1,20}+(\\S{6,1000}+)");

  /**
   * A {@code .netrc} entry, which a file of another name may hold too, as in a command that writes
   * one.
   */
  private static final Pattern NETRC_ENTRY =
      Pattern.compile(
          "(?:^|[\\s\"'])(?:machine\\s{1,20}+\\S{1,300}+|default)\\s{1,20}+login\\s{1,20}+\\S{1,300}+"
              + "\\s{1,20}+password\\s");

  /** The line of a {@code .netrc} entry that gives the login and the password alone. */
  private static final Pattern NETRC_LOGIN =
      Pattern.compile(
          "\\s{0,20}+login\\s{1,20}+\\S{1,300}+\\s{1,20}+password\\s{1,20}+\\S{1,1000}+\\s{0,20}+");

  /** A URL up to the password in its user part, or up to the port of one that has none. */
  private static final Pattern URL_USER = Pattern.compile("://(?!\\[)[^\\s\"'`/?#@:]{0,200}+:");

  /**
   * The password of a URL, up to the last {@code @} before the host. An image reference ends its
   * tag with an {@code @} too, before the digest.
   */
  private static final Pattern URL_PASSWORD =
      Pattern.compile("[^\\s\"'`/?#]{1,1000}(?=@)(?!@sha\\d{3}:)");

  /**
   * The password of a URL with a {@code /}, {@code ?} or {@code #} in it that is not encoded. What
   * stands before the first of them is the group {@code port}, since a port ends there.
   */
  private static final Pattern RAW_URL_PASSWORD =
      Pattern.compile("(?<port>[^\\s\"'`/?#@]{1,1000}+)[/?#][^\\s\"'`@]{0,1000}+(?=@)");

  private static final Pattern PORT = Pattern.compile("\\d{1,5}+");

  private static final Set<String> DATA_EXTENSIONS = Set.of("yaml", "yml", "json");

  private static final Pattern NETRC_FILE =
      Pattern.compile("[._]?netrc(?:\\.(?:txt|example|sample|template|dist))?|.*\\.netrc");

  /** {@code .env} in all its forms, {@code .npmrc} and properties. */
  private static final Pattern SETTINGS_FILE =
      Pattern.compile("\\.env(?:[.-].*)?|.*\\.(?:env|properties)|\\.npmrc");

  /** Properties that hold translated messages, by the names such files usually have. */
  private static final Pattern BUNDLE_FILE =
      Pattern.compile(
          "(?!application).*(?:messages|labels|strings|bundle|i18n|_[a-z]{2})\\.properties"
              + "|(?:messages|labels).*\\.properties");

  /** A quote that may open a value. */
  private static final Pattern QUOTE = Pattern.compile("[\"'`]");

  /** What parts a value into those runs: a marker stands for no quote and no blank. */
  private static final Pattern RUN_END = Pattern.compile("[\"'`\\s]");

  private CredentialRedactions() {}

  /** Adds to {@code redactions} every credential the lines of {@code patch} write out. */
  static void collect(
      String filename,
      PatchIndex patch,
      double entropyThreshold,
      List<SecurityScan.Redaction> redactions) {
    var lines = patch.lines();
    var reading = new Reading(AssignmentStyle.of(filename), entropyThreshold);
    boolean inKey = false;
    for (int i = 0; i < lines.size(); i++) {
      inKey = !waived(lines, i) && reading.line(lines, i, inKey, redactions);
    }
  }

  /**
   * Where the added lines of a patch write out a credential.
   *
   * @param lines the lines no allow marker covers, in the order of the patch
   * @param waivedLines the lines an allow marker covers that would otherwise count, each by its
   *     number in the new file
   */
  record Added(List<Line> lines, List<Integer> waivedLines) {

    /**
     * One added line that writes out a credential.
     *
     * @param number its number in the new file
     * @param text the line, stripped: what a fingerprint is taken from, never shown
     * @param key whether it is a line of a private key
     */
    record Line(int number, String text, boolean key) {}

    Added {
      lines = List.copyOf(lines);
      waivedLines = List.copyOf(waivedLines);
    }
  }

  /**
   * The added lines of {@code patch} that write out a credential, read as {@link #collect} reads
   * them (#1959). A registry address or a value that only names a variable is no credential, so a
   * file of those gives none.
   */
  static Added added(String filename, PatchIndex patch, double entropyThreshold) {
    var lines = patch.lines();
    var reading = new Reading(AssignmentStyle.of(filename), entropyThreshold);
    var written = new ArrayList<Added.Line>();
    var waivedLines = new ArrayList<Integer>();
    boolean inKey = false;
    for (int i = 0; i < lines.size(); i++) {
      var line = lines.get(i);
      var found = new ArrayList<SecurityScan.Redaction>();
      boolean inKeyAfter = reading.line(lines, i, inKey, found);
      boolean waived = waived(lines, i);
      inKey = !waived && inKeyAfter;
      if (line.added() && (inKeyAfter || !found.isEmpty())) {
        if (waived) {
          waivedLines.add(line.rightLine());
        } else {
          written.add(new Added.Line(line.rightLine(), line.text().strip(), inKeyAfter));
        }
      }
    }
    return new Added(written, waivedLines);
  }

  /** How the lines of one file are read. */
  private record Reading(AssignmentStyle style, double entropyThreshold) {

    /**
     * Adds what the line at {@code index} writes out; true when it is a line of a private key,
     * given whether the line before it was.
     */
    boolean line(
        List<PatchIndex.Line> lines,
        int index,
        boolean inKey,
        List<SecurityScan.Redaction> redactions) {
      var line = lines.get(index);
      boolean key =
          matched(lines, index, entropyThreshold, redactions)
              || inKey && goesOnWithKey(lines, index);
      if (key) {
        SecurityScan.addPemMaterial(line.text(), redactions);
      } else if (line.text().length() <= MAX_LINE_LENGTH) {
        // Without the carriage return a file with Windows line endings leaves on it.
        written(line.text().stripTrailing(), style, entropyThreshold, redactions);
      }
      return key;
    }
  }

  /** Adds what the scan's own rules match on a line; true when that opens a private key. */
  private static boolean matched(
      List<PatchIndex.Line> lines,
      int index,
      double entropyThreshold,
      List<SecurityScan.Redaction> redactions) {
    var line = lines.get(index);
    var next =
        index + 1 < lines.size() && follows(line, lines.get(index + 1))
            ? lines.get(index + 1).text()
            : null;
    boolean opensKey = false;
    for (var hit : SecretScanner.scan(line.text(), next, entropyThreshold)) {
      if (hit.rule() == SecurityRule.PRIVATE_KEY) {
        opensKey = true;
      } else if (hit.rule() != SecurityRule.GENERIC_SECRET
          || !assignsProperty(line.text(), line.text().indexOf(hit.literal()))) {
        redactions.add(redaction(hit.rule(), hit.literal()));
      }
    }
    return opensKey;
  }

  private static boolean goesOnWithKey(List<PatchIndex.Line> lines, int index) {
    return follows(lines.get(index - 1), lines.get(index))
        && SecretScanner.isPemBodyLine(lines.get(index).text());
  }

  /** Whether the key of the value at {@code start} names a property of a credential. */
  private static boolean assignsProperty(String line, int start) {
    return PROPERTY_KEY.matcher(line.substring(Math.max(0, start - KEY_REACH), start)).find();
  }

  /** Whether {@code next} is the line after {@code line} on one side of the same hunk. */
  private static boolean follows(PatchIndex.Line line, PatchIndex.Line next) {
    return line.hunk() == next.hunk() && line.kind() == next.kind();
  }

  private static boolean waived(List<PatchIndex.Line> lines, int index) {
    return lines.get(index).text().contains(SecurityScan.ALLOW_SECRET_MARKER)
        || (index > 0
            && lines.get(index - 1).hunk() == lines.get(index).hunk()
            && lines.get(index - 1).text().contains(SecurityScan.ALLOW_SECRET_MARKER));
  }

  /** Adds the credentials {@code line} writes out in a form the scan's own rules do not match. */
  private static void written(
      String line,
      AssignmentStyle style,
      double entropyThreshold,
      List<SecurityScan.Redaction> redactions) {
    literals(line, entropyThreshold, redactions);
    netrcPasswords(line, style, redactions);
    urlPasswords(line, redactions);
    if (style == AssignmentStyle.SETTINGS) {
      setting(line, redactions);
    }
    assignments(line, style, redactions);
  }

  /**
   * Adds the value of a line in a settings file, blanks included, whatever it is. In a comment only
   * a setting that was commented out counts, not a sentence.
   */
  private static void setting(String line, List<SecurityScan.Redaction> redactions) {
    Matcher key = SETTING.matcher(line);
    if (!key.find() || assignsProperty(line, key.end())) {
      return;
    }
    var value = settingValue(line.substring(key.end()));
    boolean sentence =
        COMMENT.matcher(line).lookingAt()
            && (key.group("operator").equals(":") || value.indexOf(' ') >= 0);
    if (!sentence && value.length() >= SecretScanner.MIN_GENERIC_LENGTH) {
      addBare(value, 0, SecretScanner.Names.HIDDEN, redactions);
    }
  }

  /** The value {@code rest} holds: up to its closing quote, or to a comment or the line's end. */
  private static String settingValue(String rest) {
    if (QUOTE.matcher(rest).lookingAt()) {
      int close = rest.indexOf(rest.charAt(0), 1);
      if (close > 0) {
        return rest.substring(1, close);
      }
    }
    var comment = TRAILING_COMMENT.matcher(rest);
    return (comment.find() ? rest.substring(0, comment.start()) : rest).strip();
  }

  /** Adds the quoted values of declarations the scan's rules do not read. */
  private static void literals(
      String line, double entropyThreshold, List<SecurityScan.Redaction> redactions) {
    SecretScanner.assignedLiterals(line, entropyThreshold)
        .forEach(
            (start, literal) -> {
              if (!assignsProperty(line, start)) {
                redactions.add(redaction(SecurityRule.GENERIC_SECRET, literal));
              }
            });
  }

  /** A password shorter than an assigned one is hidden unless it is a plain word. */
  private static void netrcPasswords(
      String line, AssignmentStyle style, List<SecurityScan.Redaction> redactions) {
    if (style != AssignmentStyle.NETRC
        && !NETRC_ENTRY.matcher(line).find()
        && !NETRC_LOGIN.matcher(line).matches()) {
      return;
    }
    Matcher password = NETRC_PASSWORD.matcher(line);
    while (password.find()) {
      var value = password.group(1);
      var names =
          style == AssignmentStyle.NETRC && value.length() >= SecretScanner.MIN_GENERIC_LENGTH
              ? SecretScanner.Names.HIDDEN
              : SecretScanner.Names.SHOWN;
      addBare(value, 0, names, redactions);
    }
  }

  /**
   * Adds the password of every URL with the marks around it, so a plain word is hidden in the URL
   * and stays in the rest of the text, and alone where it is no word.
   */
  private static void urlPasswords(String line, List<SecurityScan.Redaction> redactions) {
    Matcher user = URL_USER.matcher(line);
    while (user.find()) {
      var password = urlPassword(line, user.end());
      if (!password.isEmpty() && !SecretScanner.isUrlPasswordStandIn(password)) {
        var hidden = redaction(SecurityRule.GENERIC_SECRET, password);
        redactions.add(
            new SecurityScan.Redaction(
                ":" + hidden.literal() + "@", ":" + hidden.replacement() + "@"));
        if (password.length() >= SHORTEST) {
          addWrittenOut(password, 0, SecretScanner.Names.SHOWN, redactions);
        }
      }
    }
  }

  /** The password that starts at {@code start}, or nothing where a port does. */
  private static String urlPassword(String line, int start) {
    var encoded = URL_PASSWORD.matcher(line).region(start, line.length());
    if (encoded.lookingAt()) {
      return encoded.group();
    }
    var raw = RAW_URL_PASSWORD.matcher(line).region(start, line.length());
    return raw.lookingAt() && !isPort(raw.group("port")) && !raw.group().contains("://")
        ? raw.group()
        : "";
  }

  private static boolean isPort(String value) {
    return PORT.matcher(value).matches() || SecretScanner.isUrlPasswordStandIn(value);
  }

  private static void assignments(
      String line, AssignmentStyle style, List<SecurityScan.Redaction> redactions) {
    if (style == AssignmentStyle.SOURCE) {
      return;
    }
    Matcher assigned = ASSIGNMENT.matcher(line);
    while (assigned.find()) {
      if (!assignsProperty(line, startOf(assigned))) {
        assignment(line, assigned, style, redactions);
      }
    }
  }

  private static void assignment(
      String line,
      Matcher assigned,
      AssignmentStyle style,
      List<SecurityScan.Redaction> redactions) {
    var bare = assigned.group(BARE);
    var names = names(line, assigned, style);
    if (bare == null) {
      addWrittenOut(
          assigned.group(assigned.group(DOUBLE_QUOTED) == null ? SINGLE_QUOTED : DOUBLE_QUOTED),
          UNQUOTED_ENTROPY_BAR,
          names,
          redactions);
    } else if (!opensPhrase(line, assigned.end(), bare)
        && (style != AssignmentStyle.EXPRESSION || !isExpression(bare))) {
      addBare(bare, UNQUOTED_ENTROPY_BAR, names, redactions);
    }
  }

  /** Where the value starts, after the quote that opens it. */
  private static int startOf(Matcher assigned) {
    return Stream.of(DOUBLE_QUOTED, SINGLE_QUOTED, BARE)
        .mapToInt(assigned::start)
        .filter(start -> start >= 0)
        .findFirst()
        .orElseThrow();
  }

  /** Which names the value just matched may be, from the file and what else its line holds. */
  private static SecretScanner.Names names(String line, Matcher assigned, AssignmentStyle style) {
    return style == AssignmentStyle.DATA
            && !COMMENT.matcher(line).lookingAt()
            && REST_OF_VALUE.matcher(line).region(assigned.end(), line.length()).matches()
        ? SecretScanner.Names.SHOWN
        : SecretScanner.Names.SHOWN_IN_PROSE;
  }

  /**
   * Whether {@code value} is the first word of a quoted phrase or of a command between backticks:
   * it opens with a quote that it does not close, and the line goes on.
   */
  private static boolean opensPhrase(String line, int end, String value) {
    return QUOTE.matcher(value).lookingAt()
        && value.indexOf(value.charAt(0), 1) < 0
        && !line.substring(end).isBlank();
  }

  private static boolean isExpression(String bare) {
    return EXPRESSION.matcher(bare).lookingAt()
        || REFERENCE.matcher(CLOSING.matcher(bare).replaceFirst("")).matches();
  }

  /**
   * Adds a value without quotes, as it stands and without the marks that may close it in an inline
   * map or a statement: a line does not say whether those belong to the password. One that is no
   * credential without them is none with them.
   */
  private static void addBare(
      String value,
      double bar,
      SecretScanner.Names names,
      List<SecurityScan.Redaction> redactions) {
    var closed = CLOSING.matcher(value).replaceFirst("");
    if (!closed.isEmpty() && !SecretScanner.writesOutCredential(closed, 0, names)) {
      return;
    }
    addWrittenOut(value, bar, names, redactions);
    if (closed.length() >= SHORTEST) {
      addWrittenOut(closed, bar, names, redactions);
    }
  }

  private static void addWrittenOut(
      String value,
      double bar,
      SecretScanner.Names names,
      List<SecurityScan.Redaction> redactions) {
    if (SecretScanner.writesOutCredential(value, bar, names)) {
      redactions.add(redaction(SecurityRule.GENERIC_SECRET, value));
    }
  }

  /**
   * The redaction of {@code value}. A value that holds quotes or blanks is written as one marker
   * for each run between them, with those in place, because {@link RedactedAnchor} matches a marker
   * only to characters that are neither. Such a value shows no prefix.
   */
  static SecurityScan.Redaction redaction(SecurityRule rule, String value) {
    var quote = RUN_END.matcher(value);
    if (!quote.find()) {
      return new SecurityScan.Redaction(
          value, marker(SecretScanner.redact(new SecretScanner.Hit(rule, value, null))));
    }
    var replacement = new StringBuilder();
    int start = 0;
    do {
      replacement.append(hidden(value.substring(start, quote.start()))).append(quote.group());
      start = quote.end();
    } while (quote.find());
    return new SecurityScan.Redaction(
        value, replacement.append(hidden(value.substring(start))).toString());
  }

  private static String hidden(String run) {
    return run.isEmpty() ? "" : marker("…, " + run.codePointCount(0, run.length()) + " chars");
  }

  static String marker(String redacted) {
    return "[redacted: " + redacted + "]";
  }

  /** How a file writes an assignment, which says whether a value without quotes is a value. */
  private enum AssignmentStyle {
    /** A program: what stands after the operator without quotes is code. */
    SOURCE,
    /** Configuration as code: a bare value may be a call or an index expression. */
    EXPRESSION,
    NETRC,
    /** A list of settings: what a credential-named key holds is the credential, whatever it is. */
    SETTINGS,
    /** YAML and JSON: a value may also be a name, or a word of a schema. */
    DATA,
    /** Any other file: a shell script, documentation, no name. */
    PLAIN;

    static AssignmentStyle of(String filename) {
      var name =
          filename
              .substring(filename.replace('\\', '/').lastIndexOf('/') + 1)
              .toLowerCase(Locale.ROOT);
      var extension = name.substring(name.lastIndexOf('.') + 1);
      if (ReviewDimensionRouter.SOURCE_EXTENSIONS.contains(extension)
          && name.contains(".")
          && !name.startsWith(".")) {
        return SOURCE;
      }
      if (NETRC_FILE.matcher(name).matches()) {
        return NETRC;
      }
      if (SETTINGS_FILE.matcher(name).matches()) {
        return BUNDLE_FILE.matcher(name).matches() ? PLAIN : SETTINGS;
      }
      if (DATA_EXTENSIONS.contains(extension)) {
        return DATA;
      }
      return EXPRESSION_EXTENSIONS.contains(extension) ? EXPRESSION : PLAIN;
    }
  }
}
