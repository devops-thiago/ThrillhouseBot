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
 * :_authToken=…}), the {@code password} entry of a {@code .netrc} line, and an npm token. Removed
 * and context lines are read too, since a finding can quote those as well.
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
   * A credential-named key, an operator, then a value: quoted (group 1 or 2) or not (group 3),
   * which is also how a password that opens with a quote reads. The credential word ends where the
   * next lower-case letter does not carry it on, so {@code max_tokens} and {@code tokenizer} are no
   * such key. Every run is bounded and possessive, and the search starts only at a credential word,
   * so a line is read in linear time.
   */
  private static final Pattern ASSIGNMENT =
      Pattern.compile(
          "(?:(?i:"
              + SecretScanner.CREDENTIAL_WORD
              + "|passphrase|pwd|_auth)|(?<![A-Za-z])(?i:pass))(?![a-z])"
              + "[\\w.-]{0,40}+[\"']?\\s{0,4}+(?<operator>:=|=>|=|:)\\s{0,4}+"
              + "(?:\"(?<double>[^\"\\s]{8,1000}+)\"|'(?<single>[^'\\s]{8,1000}+)'|(?<bare>\\S{8,1000}+))");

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
      Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,99}+(?:\\.[A-Za-z_][\\w-]{0,99}+){0,10}+");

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
          "scopes");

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

  private static final String OPERATOR = "operator";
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
   * one; or the line of one that gives the login and the password alone.
   */
  private static final Pattern NETRC_ENTRY =
      Pattern.compile(
          "(?:^|[\\s\"'])(?:machine\\s{1,20}+\\S{1,300}+|default)\\s{1,20}+login\\s{1,20}+\\S{1,300}+"
              + "\\s{1,20}+password\\s"
              + "|^\\s{0,20}+login\\s{1,20}+\\S{1,300}+\\s{1,20}+password\\s{1,20}+\\S{1,1000}+\\s{0,20}+$");

  private static final Set<String> PROSE_EXTENSIONS = Set.of("md", "mdx", "adoc", "rst");

  private static final Set<String> DATA_EXTENSIONS = Set.of("yaml", "yml", "json");

  /** {@code .env} in all its forms, {@code .npmrc}, and properties but for translated messages. */
  private static final Pattern SETTINGS_FILE =
      Pattern.compile(
          "\\.env(?:[.-].*)?|.*\\.env|\\.npmrc"
              + "|(?!.*(?:messages|labels|i18n|_[a-z]{2}\\.properties$)).*\\.properties");

  /** What parts a value into the runs {@link RedactedAnchor} can match: it reads no quote. */
  private static final Pattern QUOTE = Pattern.compile("[\"'`]");

  private CredentialRedactions() {}

  /** Adds to {@code redactions} every credential the lines of {@code patch} write out. */
  static void collect(
      String filename,
      PatchIndex patch,
      double entropyThreshold,
      List<SecurityScan.Redaction> redactions) {
    var lines = patch.lines();
    var style = AssignmentStyle.of(filename);
    boolean inKey = false;
    for (int i = 0; i < lines.size(); i++) {
      if (waived(lines, i)) {
        inKey = false;
        continue;
      }
      var line = lines.get(i);
      inKey = matched(lines, i, entropyThreshold, redactions) || inKey && goesOnWithKey(lines, i);
      if (inKey) {
        SecurityScan.addPemMaterial(line.text(), redactions);
      } else if (line.text().length() <= MAX_LINE_LENGTH) {
        literals(line.text(), entropyThreshold, redactions);
        netrcPasswords(line.text(), style, redactions);
        assignments(line.text(), style, redactions);
      }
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
    return start > 0
        && PROPERTY_KEY.matcher(line.substring(Math.max(0, start - KEY_REACH), start)).find();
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
    if (style != AssignmentStyle.NETRC && !NETRC_ENTRY.matcher(line).find()) {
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
    double bar = names == SecretScanner.Names.HIDDEN ? 0 : UNQUOTED_ENTROPY_BAR;
    if (bare == null) {
      addWrittenOut(
          assigned.group(DOUBLE_QUOTED) == null
              ? assigned.group(SINGLE_QUOTED)
              : assigned.group(DOUBLE_QUOTED),
          bar,
          names,
          redactions);
    } else if (opensPhrase(line, assigned.end(), bare)) {
      if (style == AssignmentStyle.SETTINGS) {
        phrase(line, assigned.start(BARE), redactions);
      }
    } else if (style != AssignmentStyle.EXPRESSION || !isExpression(bare)) {
      addBare(bare, bar, names, redactions);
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
    boolean whole = REST_OF_VALUE.matcher(line).region(assigned.end(), line.length()).matches();
    boolean comment = COMMENT.matcher(line).lookingAt();
    if (style == AssignmentStyle.SETTINGS && whole) {
      return comment && !assigned.group(OPERATOR).contains("=")
          ? SecretScanner.Names.SHOWN_IN_PROSE
          : SecretScanner.Names.HIDDEN;
    }
    return style == AssignmentStyle.DATA && whole && !comment
        ? SecretScanner.Names.SHOWN
        : SecretScanner.Names.SHOWN_IN_PROSE;
  }

  /** Adds a quoted passphrase of several words, whose opening quote is at {@code start}. */
  private static void phrase(String line, int start, List<SecurityScan.Redaction> redactions) {
    int close = line.indexOf(line.charAt(start), start + 1);
    if (close > 0) {
      addWrittenOut(line.substring(start + 1, close), 0, SecretScanner.Names.HIDDEN, redactions);
    }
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
   * The redaction of {@code value}. A value that holds quotes is written as one marker for each run
   * between them, with the quotes in place, because {@link RedactedAnchor} matches a marker only to
   * characters that are no quote. Such a value shows no prefix.
   */
  static SecurityScan.Redaction redaction(SecurityRule rule, String value) {
    var quote = QUOTE.matcher(value);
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
      if (ReviewDimensionRouter.SOURCE_EXTENSIONS.contains(extension) && name.indexOf('.') > 0) {
        return SOURCE;
      }
      if (PROSE_EXTENSIONS.contains(extension)) {
        return PLAIN;
      }
      if (name.contains("netrc")) {
        return NETRC;
      }
      if (SETTINGS_FILE.matcher(name).matches()) {
        return SETTINGS;
      }
      if (DATA_EXTENSIONS.contains(extension)) {
        return DATA;
      }
      return EXPRESSION_EXTENSIONS.contains(extension) ? EXPRESSION : PLAIN;
    }
  }
}
